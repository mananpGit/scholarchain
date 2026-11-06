package scholarchain.hadoop.pipeline

import org.apache.hadoop.conf.Configuration
import scholarchain.hadoop.testsupport.LocalHadoop

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import scala.jdk.CollectionConverters.*

/** The local bounded run and the primary gate: run the whole chain twice through LocalJobRunner at
  * one fixed output root, and compare every output file's checksum and every counter.
  *
  * Both runs write to the same root (the run moved aside first), because the output URI is part of
  * every record's provenance. Run it with:
  *
  * {{{
  * sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun samples"
  * sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix"
  * sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix-spread"
  * }}}
  *
  * `samples` uses everything under `datasets/samples`. `raw-dblp-prefix` reads the 32 MiB dblp prefix, whose
  * gzip tail is cut on purpose (hence `--allow-truncated-gzip`). `raw-dblp-prefix-spread` adds the dblp spread
  * slice and swaps the OpenAlex sample for the 4,000-work subset. The prefix and the slice carry different
  * snapshot labels, so it also passes `--allow-mixed-snapshot-labels`. Each mode writes only under
  * `modules/hadoop/target/bounded-run/<mode>`.
  */
object LocalBoundedRun:
  private def git(repo: Path, args: String*): String =
    val p =
      new ProcessBuilder(("git" +: args)*).directory(repo.toFile).redirectErrorStream(true).start()
    val out = new String(p.getInputStream.readAllBytes(), UTF_8)
    if p.waitFor() != 0 then throw IllegalStateException(s"git ${args.mkString(" ")} failed: $out")
    out

  /** Run B: the prefix plus the spread slice, whose labels differ, so it needs the opt-in flag. */
  val PrefixSpread = "raw-dblp-prefix-spread"
  val Modes: Seq[String] = Seq("samples", "raw-dblp-prefix", PrefixSpread)

  /** The one directory a mode deletes at start and writes: `target/bounded-run/<mode>`. A mode is
    * checked first, so no other directory, such as another mode's, is ever named. `deleteTree` walks
    * exactly the path it is given, so `raw-dblp-prefix-spread` never touches `raw-dblp-prefix`.
    */
  def outputDir(repo: Path, mode: String): Path =
    if !Modes.contains(mode) then throw IllegalArgumentException(s"unknown mode $mode")
    val runs = repo.resolve("modules/hadoop/target/bounded-run")
    val base = runs.resolve(mode)
    require(base.getParent == runs && base.getFileName.toString == mode, s"bad output dir $base")
    base

  def main(args: Array[String]): Unit =
    val mode = args.headOption.getOrElse("samples")
    val repo = Paths.get("../..").toAbsolutePath.normalize
    val base = outputDir(repo, mode)
    LocalHadoop.deleteTree(base)
    Files.createDirectories(base)
    val root = base.resolve("pipeline")
    val commit = git(repo, "rev-parse", "HEAD").strip()
    val dirty = git(repo, "status", "--porcelain").strip().nonEmpty
    val argv = arguments(mode, repo, root, commit, dirty)
    val config = PipelineConfig.parse(argv).fold(m => throw IllegalArgumentException(m), identity)
    run(mode, base, root, commit, dirty, config)

  /** The driver arguments of a mode. Pure, so the modes can be checked without running a job. */
  def arguments(
      mode: String,
      repo: Path,
      root: Path,
      commit: String,
      dirty: Boolean
  ): Seq[String] =
    val samples = repo.resolve("datasets/samples")

    def sampleUris(paths: String*): String =
      paths.map(p => LocalHadoop.uri(samples.resolve(p))).mkString(",")

    val prefix = LocalHadoop.uri(
      repo.resolve("datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431")
    )
    val dblp = mode match
      case "samples" => sampleUris("dblp/dblp-sample.xml", "synthetic/dblp-edge-cases.xml")
      case "raw-dblp-prefix" => sampleUris("synthetic/dblp-edge-cases.xml") + "," + prefix
      case PrefixSpread =>
        sampleUris("synthetic/dblp-edge-cases.xml") + "," + prefix + "," +
          sampleUris("dblp/dblp-2026-10-03-spread-441.xml")
      case other => throw IllegalArgumentException(s"unknown mode $other")
    val openalex = mode match
      case PrefixSpread =>
        sampleUris(
          "openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl",
          "synthetic/openalex-edge-cases.jsonl"
        )
      case _ =>
        sampleUris("openalex/openalex-works-sample.jsonl", "synthetic/openalex-edge-cases.jsonl")

    Seq(
      "--output-root",
      LocalHadoop.uri(root),
      "--manifest",
      LocalHadoop.uri(repo.resolve("datasets/dataset-manifest.yaml")),
      "--git-commit",
      commit,
      "--git-dirty",
      dirty.toString,
      "--input",
      s"dblp=$dblp",
      "--input",
      s"openalex=$openalex",
      "--input",
      "crossref=" + sampleUris("crossref/crossref-works-sample.jsonl"),
      "--input",
      "opencitations=" + sampleUris("opencitations/opencitations-references-sample.jsonl"),
      "--input",
      "ror=" + sampleUris("ror/ror-organizations-sample.jsonl")
    ) ++ (mode match
      case "raw-dblp-prefix" =>
        Seq("--allow-truncated-gzip", "--max-block-size", "50", "--reducers", "8")
      case PrefixSpread =>
        Seq(
          "--allow-truncated-gzip",
          "--max-block-size",
          "50",
          "--reducers",
          "8",
          PipelineConfig.AllowMixedSnapshotLabelsFlag
        )
      case _ => Nil)

  private def run(
      mode: String,
      base: Path,
      root: Path,
      commit: String,
      dirty: Boolean,
      config: PipelineConfig
  ): Unit =
    def runOnce(label: String): (Path, Seq[JobResult]) =
      val scratch = base.resolve(s"scratch-$label")
      val conf: Configuration =
        LocalHadoop.conf(scratch, sortMb = if mode == "samples" then 32 else 200)
      if mode != "samples" then
        // LocalJobRunner shares one heap among reducers that each assume 70% of it for in-memory
        // shuffle. A first raw run lost J09 to `localfetcher: Retried waiting for GCLocker too
        // often`. These settings change only local memory use, not any output or run ID.
        conf.setInt("mapreduce.local.reduce.tasks.maximum", 1)
        conf.setFloat("mapreduce.reduce.shuffle.input.buffer.percent", 0.25f)
      val results = PipelineDriver.runChain(conf, config)
      val destination = base.resolve(label)
      Files.move(root, destination, StandardCopyOption.ATOMIC_MOVE)
      (destination, results)

    val (run1, results1) = runOnce("run1")
    val (run2, results2) = runOnce("run2")

    def countersOf(results: Seq[JobResult]): Seq[String] =
      results.flatMap { r =>
        r.provenance.counters.map(c =>
          s"${r.stage}\t${r.datasetId}\t${c.group}\t${c.name}\t${c.value}"
        )
      }
    val counters1 = countersOf(results1)
    val counters2 = countersOf(results2)
    Files.write(base.resolve("counters-run1.tsv"), counters1.asJava, UTF_8)
    Files.write(base.resolve("counters-run2.tsv"), counters2.asJava, UTF_8)

    val sums1 = LocalHadoop.checksums(run1)
    val sums2 = LocalHadoop.checksums(run2)
    val keys = (sums1.keySet ++ sums2.keySet).toVector.sorted
    val different = keys.filter(k => sums1.get(k) != sums2.get(k))
    def listing(sums: Map[String, String]) =
      sums.toSeq.sortBy(_._1).map((k, v) => s"$v  $k").asJava
    Files.write(base.resolve("checksums-run1.txt"), listing(sums1), UTF_8)
    Files.write(base.resolve("checksums-run2.txt"), listing(sums2), UTF_8)

    val countersEqual = counters1 == counters2
    println(s"[bounded-run] mode=$mode commit=$commit dirty=$dirty")
    println(
      s"[bounded-run] files run1=${sums1.size} run2=${sums2.size} differing=${different.size}"
    )
    different.take(20).foreach(d => println(s"[bounded-run] DIFFERENT $d"))
    println(s"[bounded-run] counters identical=$countersEqual")
    println(s"[bounded-run] output $base")
    val ok = different.isEmpty && countersEqual
    println(s"[bounded-run] deterministic check ${if ok then "PASS" else "FAIL"}")
    if !ok then sys.exit(1)
