package scholarchain.spark.tools

import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.*

import java.io.{BufferedReader, FileInputStream, InputStreamReader}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.zip.GZIPInputStream
import scala.jdk.CollectionConverters.*

/** Read-only inspection of the Round 1 inputs: headers, a few raw lines, inferred JSON schemas, and
  * counts. Writes nothing. Usage: InputInspect <phase5RunDir> <j09RunDir>
  */
object InputInspect:
  private def gzLines(p: Path, n: Int): List[String] =
    val r = BufferedReader(
      InputStreamReader(GZIPInputStream(FileInputStream(p.toFile)), StandardCharsets.UTF_8)
    )
    try Iterator.continually(r.readLine()).takeWhile(_ != null).take(n).toList
    finally r.close()

  def main(args: Array[String]): Unit =
    val er = Paths.get(args(0))
    val j09 = Paths.get(args(1))
    val spark = SparkSession
      .builder()
      .master("local[8]")
      .appName("phase6-input-inspect")
      .config("spark.sql.shuffle.partitions", "64")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    def say(s: String): Unit = println(s"INSPECT $s")

    for f <- Seq("researcher-clusters.tsv.gz", "work-clusters.tsv.gz") do
      val p = er.resolve("resolved-entities").resolve(f)
      say(s"== $f head:")
      gzLines(p, 4).foreach(l => say("  " + l.take(400)))
      val df = spark.read
        .option("header", "true")
        .option("sep", "\t")
        .option("quote", "\u0000")
        .csv(p.toUri.toString)
      say(s"$f columns=${df.columns.mkString(",")} rows=${df.count()}")
      say(s"$f distinct cluster_id=${df.select("cluster_id").distinct().count()}")

    for set <- Seq("accepted", "rejected", "unresolved", "conflict") do
      val dir = er.resolve("decisions").resolve(set)
      val parts = Files
        .list(dir)
        .iterator()
        .asScala
        .map(_.getFileName.toString)
        .filter(_.startsWith("part-"))
        .toList
        .sorted
      say(s"== decisions/$set parts=${parts.mkString(",")}")
      if set == "accepted" then
        gzLines(dir.resolve(parts.head), 1).foreach(l => say("  c-sample " + l.take(1500)))
        parts
          .find(_.startsWith("part-x"))
          .foreach(x => gzLines(dir.resolve(x), 1).foreach(l => say("  x-sample " + l.take(1500))))
        parts
          .find(_.startsWith("part-w"))
          .foreach(x => gzLines(dir.resolve(x), 1).foreach(l => say("  w-sample " + l.take(1500))))
      val df = spark.read
        .option("pathGlobFilter", "part-*.jsonl.gz")
        .json(dir.toUri.toString)
        .withColumn("file", col("_metadata.file_name"))
      if set == "accepted" then say(s"accepted schema:\n${df.schema.treeString}")
      val byFile = df
        .groupBy(
          substring(col("file"), 1, 6).as("filePrefix"),
          col("decision"),
          substring_index(col("sourceId"), ":", 1).as("srcKind"),
          substring_index(col("targetId"), ":", 1).as("tgtKind")
        )
        .count()
        .orderBy("filePrefix", "decision", "srcKind", "tgtKind")
        .collect()
      byFile.foreach(r => say(s"  $set ${r.mkString(" | ")}"))
    Files
      .list(j09)
      .iterator()
      .asScala
      .filter(Files.isDirectory(_))
      .toList
      .sortBy(_.toString)
      .foreach { d =>
        val n = spark.read.text(d.resolve("part-r-*").toString).count()
        say(s"J09 ${d.getFileName} lines=$n")
      }
    spark.stop()
