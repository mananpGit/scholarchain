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
  * }}}
  *
  * `samples` uses everything under `datasets/samples`. `raw-dblp-prefix` reads the 32 MiB dblp prefix, whose
  * gzip tail is cut on purpose (hence `--allow-truncated-gzip`).
  */
object LocalBoundedRun:
  private def git(repo: Path, args: String*): String =
    val p =
      new ProcessBuilder(("git" +: args)*).directory(repo.toFile).redirectErrorStream(true).start()
    val out = new String(p.getInputStream.readAllBytes(), UTF_8)
    if p.waitFor() != 0 then throw IllegalStateException(s"git ${args.mkString(" ")} failed: $out")
    out

  def main(args: Array[String]): Unit =
    val mode = args.headOption.getOrElse("samples")
    val repo = Paths.get("../..").toAbsolutePath.normalize
    val base = repo.resolve("modules/hadoop/target/bounded-run").resolve(mode)
    LocalHadoop.deleteTree(base)
    Files.createDirectories(base)
    val root = base.resolve("pipeline")
    val samples = repo.resolve("datasets/samples")

    def sampleUris(paths: String*): String =
      paths.map(p => LocalHadoop.uri(samples.resolve(p))).mkString(",")

    val dblp = mode match
      case "samples" => sampleUris("dblp/dblp-sample.xml", "synthetic/dblp-edge-cases.xml")
      case "raw-dblp-prefix" =>
        sampleUris("synthetic/dblp-edge-cases.xml") + "," + LocalHadoop.uri(
          repo.resolve(
            "datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431"
          )
        )
      case other => throw IllegalArgumentException(s"unknown mode $other")

    val commit = git(repo, "rev-parse", "HEAD").strip()
    val dirty = git(repo, "status", "--porcelain").strip().nonEmpty

    val argv = Seq(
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
      "openalex=" + sampleUris(
        "openalex/openalex-works-sample.jsonl",
        "synthetic/openalex-edge-cases.jsonl"
      ),
      "--input",
      "crossref=" + sampleUris("crossref/crossref-works-sample.jsonl"),
      "--input",
      "opencitations=" + sampleUris("opencitations/opencitations-references-sample.jsonl"),
      "--input",
      "ror=" + sampleUris("ror/ror-organizations-sample.jsonl")
    ) ++ (if mode == "raw-dblp-prefix" then
            Seq("--allow-truncated-gzip", "--max-block-size", "50", "--reducers", "8")
          else Nil)
    val config = PipelineConfig.parse(argv).fold(m => throw IllegalArgumentException(m), identity)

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
