package scholarchain.hadoop.pipeline

import munit.FunSuite
import scholarchain.hadoop.testsupport.{Fixtures, LocalHadoop}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** The bounded-run modes' arguments and output directories. No job runs here. */
class LocalBoundedRunModesSuite extends FunSuite:
  private val repo = Paths.get("../..").toAbsolutePath.normalize
  private val root = repo.resolve("modules/hadoop/target/bounded-run-modes-suite/pipeline")
  private val commit = "a" * 40
  private def sample(p: String) = LocalHadoop.uri(repo.resolve("datasets/samples").resolve(p))
  private val prefixPath =
    repo.resolve("datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431")
  private val prefix = LocalHadoop.uri(prefixPath)

  private def args(mode: String) = LocalBoundedRun.arguments(mode, repo, root, commit, false)

  private def common(dblp: String, openalex: String) = Seq(
    "--output-root",
    LocalHadoop.uri(root),
    "--manifest",
    LocalHadoop.uri(repo.resolve("datasets/dataset-manifest.yaml")),
    "--git-commit",
    commit,
    "--git-dirty",
    "false",
    "--input",
    s"dblp=$dblp",
    "--input",
    s"openalex=$openalex",
    "--input",
    "crossref=" + sample("crossref/crossref-works-sample.jsonl"),
    "--input",
    "opencitations=" + sample("opencitations/opencitations-references-sample.jsonl"),
    "--input",
    "ror=" + sample("ror/ror-organizations-sample.jsonl")
  )

  private val sampleOpenAlex =
    sample("openalex/openalex-works-sample.jsonl") + "," +
      sample("synthetic/openalex-edge-cases.jsonl")

  test("the samples and raw-dblp-prefix modes pass the same arguments as before run B's mode") {
    assertEquals(
      args("samples"),
      common(
        sample("dblp/dblp-sample.xml") + "," + sample("synthetic/dblp-edge-cases.xml"),
        sampleOpenAlex
      )
    )
    assertEquals(
      args("raw-dblp-prefix"),
      common(sample("synthetic/dblp-edge-cases.xml") + "," + prefix, sampleOpenAlex) ++
        Seq("--allow-truncated-gzip", "--max-block-size", "50", "--reducers", "8")
    )
  }

  test("raw-dblp-prefix-spread adds the spread slice, the OpenAlex subset, and the opt-in flag") {
    assertEquals(
      args("raw-dblp-prefix-spread"),
      common(
        sample("synthetic/dblp-edge-cases.xml") + "," + prefix + "," +
          sample("dblp/dblp-2026-10-03-spread-441.xml"),
        sample("openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl") + "," +
          sample("synthetic/openalex-edge-cases.jsonl")
      ) ++ Seq(
        "--allow-truncated-gzip",
        "--max-block-size",
        "50",
        "--reducers",
        "8",
        "--allow-mixed-snapshot-labels"
      )
    )
    val spread = PipelineConfig.parse(args("raw-dblp-prefix-spread")).toOption.get
    val prefixOnly = PipelineConfig.parse(args("raw-dblp-prefix")).toOption.get
    assert(spread.allowMixedSnapshotLabels)
    assert(!prefixOnly.allowMixedSnapshotLabels)
    Seq("crossref", "opencitations", "ror").foreach(id =>
      assertEquals(spread.inputs(id), prefixOnly.inputs(id), id)
    )
    assertEquals(
      spread.copy(inputs = prefixOnly.inputs, allowMixedSnapshotLabels = false),
      prefixOnly
    )
  }

  test("each mode deletes and writes only its own directory, and an unknown mode names none") {
    val runs = repo.resolve("modules/hadoop/target/bounded-run")
    val dirs = LocalBoundedRun.Modes.map(m => m -> LocalBoundedRun.outputDir(repo, m)).toMap
    dirs.foreach((m, d) => assertEquals(d, runs.resolve(m)))
    val spread = dirs("raw-dblp-prefix-spread")
    val prefixOnly = dirs("raw-dblp-prefix")
    assertNotEquals(spread, prefixOnly)
    assert(!spread.startsWith(prefixOnly) && !prefixOnly.startsWith(spread))
    Seq("", "..", "../x", "raw-dblp-prefix/x", "other").foreach { m =>
      intercept[IllegalArgumentException](LocalBoundedRun.outputDir(repo, m))
    }
  }

  test("run B's inputs pass verification, filed under the joined dblp label and the subset's") {
    assume(Files.isRegularFile(prefixPath), s"the raw prefix is not on this machine: $prefixPath")
    val manifestPath = repo.resolve("datasets/dataset-manifest.yaml")
    val manifest = ManifestInfo
      .parse(new String(Files.readAllBytes(manifestPath), UTF_8), Fixtures.Manifest)
      .toOption
      .get
    val config = PipelineConfig.parse(args("raw-dblp-prefix-spread")).toOption.get
    val conf = LocalHadoop.conf(Fixtures.tempDir("bounded-run-modes"))
    val checked = InputVerification.verify(conf, config, manifest)
    assertEquals(
      checked("dblp").snapshot,
      "dblp-2026-10-03-prefix-33554431+dblp-2026-10-03-sample-19516"
    )
    val subset = "datasets/samples/openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl"
    assertEquals(
      Some(checked("openalex").snapshot),
      manifest.inputFor("openalex", subset).flatMap(_.snapshotLabel)
    )
    val withoutFlag = config.copy(allowMixedSnapshotLabels = false)
    val message = intercept[IllegalArgumentException](
      InputVerification.verify(conf, withoutFlag, manifest)
    ).getMessage
    assert(message.contains("dataset dblp has non-synthetic inputs with differing"), message)
  }
