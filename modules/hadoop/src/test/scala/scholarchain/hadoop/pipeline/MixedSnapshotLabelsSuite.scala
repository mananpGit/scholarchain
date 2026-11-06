package scholarchain.hadoop.pipeline

import munit.FunSuite
import scholarchain.core.ids.StableIds
import scholarchain.hadoop.testsupport.{Fixtures, LocalHadoop}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

/** The opt-in `--allow-mixed-snapshot-labels`. The default refusal is covered, unchanged, by
  * `InputVerificationSuite`; these tests add the opt-in behaviour and the default-invariance pin.
  */
class MixedSnapshotLabelsSuite extends FunSuite:
  private val Flag = "--allow-mixed-snapshot-labels"
  private val repo = Paths.get("../..").toAbsolutePath.normalize
  private val manifestPath = repo.resolve("datasets/dataset-manifest.yaml")
  private lazy val real =
    ManifestInfo
      .parse(new String(Files.readAllBytes(manifestPath), UTF_8), Fixtures.Manifest)
      .toOption
      .get
  private lazy val scratch: Path = Fixtures.tempDir("mixed-snapshot-labels")

  private val dblpSynthetic = "datasets/samples/synthetic/dblp-edge-cases.xml"
  private val rawPrefix =
    "datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431"
  private val spread = "datasets/samples/dblp/dblp-2026-10-03-spread-441.xml"

  /** Fixed arguments, so the pinned values below are those of the code before the option. */
  private val fixed = Seq(
    "--output-root",
    "file:///root",
    "--manifest",
    "file:///repo/datasets/dataset-manifest.yaml",
    "--git-commit",
    "a" * 40,
    "--git-dirty",
    "false",
    "--input",
    "dblp=file:///a"
  )

  private def parsed(args: Seq[String]): PipelineConfig =
    PipelineConfig.parse(args).fold(m => throw IllegalArgumentException(m), identity)

  private def runIdOf(c: PipelineConfig): String =
    StableIds
      .runId(
        "J01-DblpExtract",
        "a" * 40,
        "dblp",
        Some("fixture"),
        Some("sha256:" + "b" * 64),
        StableIds.runConfigHash(c.parameters),
        Seq("file:///a")
      )
      .toOption
      .get
      .value

  private def config(
      name: String,
      manifest: Path,
      inputs: Map[String, Seq[String]],
      extra: String*
  ): PipelineConfig =
    parsed(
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

  private def verify(c: PipelineConfig, m: ManifestInfo): Map[String, DatasetInputs] =
    InputVerification.verify(LocalHadoop.conf(scratch.resolve("v")), c, m)

  private def refusal(body: => Any): String =
    intercept[IllegalArgumentException](body).getMessage

  /** A small repository of its own: (path, text, label, synthetic). */
  private def fixture(
      name: String,
      entries: (String, String, String, Boolean)*
  ): (Path, ManifestInfo) =
    val root = scratch.resolve(name)
    Files.createDirectories(root.resolve("datasets"))
    val body = entries
      .map((path, text, label, synthetic) =>
        val file = root.resolve(path)
        Files.createDirectories(file.getParent)
        Files.write(file, text.getBytes(UTF_8))
        val sum = "sha256:" + LocalHadoop.sha256(file)
        s"""      - path: $path
           |        sha256: "$sum"
           |        snapshot_label: $label
           |        parent_snapshot: null
           |        synthetic: $synthetic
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

  private def record(key: String): String =
    s"""<dblp><article key="$key"><author>Ann Lee</author><title>T $key.</title><year>2020</year></article></dblp>"""

  /** a.xml carries the later label, so a path-ordered join and a label-ordered join differ. */
  private def differing(name: String, text: String => String = _ => "<dblp/>") =
    fixture(
      name,
      ("datasets/samples/a.xml", text("a"), "label-z", false),
      ("datasets/samples/b.xml", text("b"), "label-m", false),
      ("datasets/samples/s.xml", text("s"), "label-synthetic", true)
    )

  private def urisOf(manifest: Path, names: String*): Seq[String] =
    val root = manifest.getParent.getParent
    names.map(n => LocalHadoop.uri(root.resolve(s"datasets/samples/$n")))

  // ---- Parsing --------------------------------------------------------------------------------------

  test(
    "the flag is off by default, set by --allow-mixed-snapshot-labels, and refused if repeated"
  ) {
    assert(!parsed(fixed).allowMixedSnapshotLabels)
    assert(parsed(fixed :+ Flag).allowMixedSnapshotLabels)
    assertEquals(
      PipelineConfig.parse(fixed ++ Seq(Flag, Flag)).left.toOption,
      Some(s"repeated argument $Flag")
    )
    assert(PipelineConfig.Usage.contains(Flag), PipelineConfig.Usage)
  }

  // ---- Default invariance --------------------------------------------------------------------------

  test("unset, the parameters, configHash, and run ID are those of the code before the option") {
    val unset = parsed(fixed)
    // Pinned from commit e1ed4254b3a8db8811c694ac5dd91df2d3d88792, before the option existed.
    assertEquals(
      unset.parameters,
      Map(
        "git.dirty" -> "false",
        "mapreduce.job.reduces" -> "4",
        "mapreduce.map.output.compress.codec" -> "org.apache.hadoop.io.compress.DefaultCodec",
        "scholarchain.blocking.max-block-size" -> "1000",
        "scholarchain.dblp.allow-truncated-gzip" -> "false",
        "scholarchain.dblp.encoding" -> "ISO-8859-1",
        "scholarchain.exact.max-group-size" -> "5000",
        "scholarchain.inputs.verification" -> "manifest",
        "scholarchain.team.expansion-limit" -> "5000",
        "scholarchain.team.oversize-threshold" -> "100",
        "scholarchain.year.max" -> "2027",
        "scholarchain.year.min" -> "1000"
      )
    )
    assertEquals(
      StableIds.runConfigHash(unset.parameters),
      "sha256:8438088b39950842b7cb89be232c113b61ef36ac8f5e76150c5e5d461f2022d9"
    )
    assertEquals(runIdOf(unset), "run:a3badb4b85fd03281ab5df0f3232680f")
    assert(!unset.parameters.keys.exists(_.contains("snapshot-labels")), unset.parameters.toString)
    // The case-class default and the parsed default agree, so no caller passes the flag by accident.
    assertEquals(unset.copy(allowMixedSnapshotLabels = false), unset)
  }

  test("set, the flag adds exactly one parameter, so configHash and the run ID change") {
    val unset = parsed(fixed)
    val set = parsed(fixed :+ Flag)
    assertEquals(
      set.parameters,
      unset.parameters + ("scholarchain.inputs.snapshot-labels" -> "mixed-sorted-joined")
    )
    assertNotEquals(
      StableIds.runConfigHash(set.parameters),
      StableIds.runConfigHash(unset.parameters)
    )
    assertNotEquals(runIdOf(set), runIdOf(unset))
  }

  // ---- The label rule ------------------------------------------------------------------------------

  test("with the flag, differing labels are sorted and joined with '+', in either input order") {
    val (manifest, m) = differing("join")
    val uris = urisOf(manifest, "a.xml", "b.xml", "s.xml")
    val orders = Seq(uris, uris.reverse, Seq(uris(1), uris(2), uris(0)))
    val labels = orders.map { order =>
      verify(config("join-run", manifest, Map("dblp" -> order), Flag), m)("dblp").snapshot
    }
    assertEquals(labels.distinct, Seq("label-m+label-z"))
  }

  test("without the flag, the same differing labels still stop the run") {
    val (manifest, m) = differing("default")
    val uris = urisOf(manifest, "a.xml", "b.xml")
    val c = config("default-run", manifest, Map("dblp" -> uris))
    assert(!c.allowMixedSnapshotLabels)
    Seq(uris, uris.reverse).foreach { order =>
      val message = refusal(verify(config("default-run", manifest, Map("dblp" -> order)), m))
      assert(message.contains("differing snapshot labels: label-m, label-z"), message)
    }
  }

  test("run B's dblp mix joins the prefix and spread labels only with the flag") {
    val entries = Seq(rawPrefix, spread, dblpSynthetic).map(real.inputFor("dblp", _).get)
    val upstream = real.snapshots.get("dblp")
    val expected = "dblp-2026-10-03-prefix-33554431+dblp-2026-10-03-sample-19516"
    assertEquals(
      InputVerification.snapshotLabel("dblp", entries, upstream, allowMixed = true),
      Right(expected)
    )
    assertEquals(
      InputVerification.snapshotLabel("dblp", entries.reverse, upstream, allowMixed = true),
      Right(expected)
    )
    assert(InputVerification.snapshotLabel("dblp", entries, upstream).isLeft)
  }

  test(
    "the flag does not change synthetic-only, no-snapshot, missing-label, or single-label cases"
  ) {
    def entry(path: String, label: Option[String], synthetic: Boolean) =
      ManifestInput("d", path, "sha256:" + "0" * 64, label, None, synthetic)
    val cases = Seq(
      Seq(entry("s1", Some("x"), true), entry("s2", Some("y"), true)) -> Some("u"),
      Seq(entry("r", None, false)) -> None,
      Seq(entry("r1", Some("x"), false), entry("r2", None, false)) -> None,
      Seq(entry("r1", Some("x"), false), entry("s", Some("y"), true)) -> Some("u"),
      Seq(entry("r1", None, false), entry("r2", Some("u"), false)) -> Some("u")
    )
    cases.foreach { (entries, upstream) =>
      assertEquals(
        InputVerification.snapshotLabel("d", entries, upstream, allowMixed = true),
        InputVerification.snapshotLabel("d", entries, upstream),
        entries.toString
      )
    }
    assert(
      InputVerification
        .snapshotLabel("d", cases(2)._1, None, allowMixed = true)
        .swap
        .exists(_.contains("differing snapshot labels: none, x"))
    )
    val message = refusal(
      verify(
        config(
          "syn",
          manifestPath,
          Map("dblp" -> Seq(LocalHadoop.uri(repo.resolve(dblpSynthetic)))),
          Flag
        ),
        real
      )
    )
    assert(message.contains("only synthetic inputs"), message)
  }

  test("the unverified route ignores the flag and keeps the manifest snapshot") {
    val generated = scratch.resolve("generated.xml")
    Files.write(generated, "<dblp/>".getBytes(UTF_8))
    val c = config(
      "u",
      manifestPath,
      Map("dblp" -> Seq(LocalHadoop.uri(generated))),
      "--unverified-inputs",
      Flag
    )
    assertEquals(verify(c, real)("dblp").snapshot, real.snapshots("dblp"))
  }

  test("a real run with the flag files outputs under the joined label and hashes the flag") {
    val (manifest, m) = differing("chain", record)
    val uris = urisOf(manifest, "a.xml", "b.xml", "s.xml")
    val c = config("chain", manifest, Map("dblp" -> uris), Flag)
    val results = PipelineDriver.runChain(LocalHadoop.conf(scratch.resolve("chain-s")), c)
    val j01 = results.find(_.stage == "J01-DblpExtract").get
    assertEquals(j01.snapshot, "label-m+label-z")
    assert(j01.outputUri.contains("/snapshot=label-m+label-z/run="), j01.outputUri)
    val parameters = ujson.read(
      Files.readAllBytes(
        Paths.get(java.net.URI.create(j01.outputUri)).resolve(JobRunner.ParameterFile)
      )
    )
    assertEquals(
      parameters.obj.get("scholarchain.inputs.snapshot-labels").map(_.str),
      Some("mixed-sorted-joined")
    )
  }
