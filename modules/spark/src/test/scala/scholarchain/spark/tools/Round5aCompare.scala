package scholarchain.spark.tools

import org.apache.hadoop.fs.Path as HPath
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.{Column, DataFrame, SparkSession}
import scholarchain.spark.phase6.Summaries

import java.net.URI
import java.util.regex.Pattern

/** Read-only comparison of the Round 4 output with its Round 5a rerun (writes nothing).
  *
  * Per table (every table under `tables` and under `export/<role>`): row counts, column sets, and an order-independent
  * content hash (sum of xxhash64 over all columns). For `*_summary` tables the hash excludes
  * `summary`. The texts are joined by key: rows whose text changed, and rows still different after
  * both texts are normalised by turning every registered singular phrase after a count of exactly
  * 1 back into its plural (must be 0). Also checks that the sorted list tables are sorted by their
  * key inside every file of the rerun. Usage: Round5aCompare <old URI> <new URI>
  */
object Round5aCompare:
  private val SummaryKeys = Map(
    "researcher_summary" -> "researcherId",
    "community_summary" -> "communityId",
    "paper_summary" -> "workId",
    "topic_summary" -> "topicId",
    "path_summary" -> "pairId"
  )
  private val Parts = Seq("includeProbabilisticMerges", "windowStart", "windowEnd")

  /** Old wording: plural after a count of exactly 1, and "authored them" for one work. */
  def normalise(c: Column): Column =
    val plural = Summaries.PluralForms.foldLeft(c) { case (acc, (s, p)) =>
      regexp_replace(acc, s"(?<![0-9.])1 ${Pattern.quote(s)}(?![a-z])", s"1 $p")
    }
    regexp_replace(plural, Pattern.quote(" authored it; years "), " authored them; years ")

  def main(args: Array[String]): Unit =
    val (oldBase, newBase) = (args(0), args(1))
    val spark = SparkSession
      .builder()
      .master("local[8]")
      .appName("phase6-round5a-compare")
      .config("spark.sql.shuffle.partitions", "64")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    val conf = spark.sparkContext.hadoopConfiguration
    def say(s: String): Unit = println(s"R5C $s")
    def dirs(uri: String): Seq[String] =
      val p = HPath(URI(uri))
      val fs = p.getFileSystem(conf)
      if !fs.exists(p) then Nil
      else fs.listStatus(p).toSeq.filter(_.isDirectory).map(_.getPath.getName).sorted
    def hash(d: DataFrame, cols: Seq[String]): String =
      String.valueOf(d.select(sum(xxhash64(cols.map(col)*).cast("decimal(38,0)"))).head().get(0))
    try
      val rels = dirs(s"$oldBase/tables").map(t => s"tables/$t") ++
        Seq("primary-refined", "secondary-full").flatMap(r =>
          dirs(s"$oldBase/export/$r").map(t => s"export/$r/$t")
        )
      val newRels = dirs(s"$newBase/tables").map(t => s"tables/$t") ++
        Seq("primary-refined", "secondary-full").flatMap(r =>
          dirs(s"$newBase/export/$r").map(t => s"export/$r/$t")
        )
      say(
        s"tables old=${rels.size} new=${newRels.size} onlyOld=${rels.diff(newRels).mkString(",")} onlyNew=${newRels.diff(rels).mkString(",")}"
      )
      var mismatches = 0
      // Optional (from, to) pairs applied to the old side's *Uri string columns before hashing:
      // URIs embed the output folder or the export target, which legitimately change.
      val replacements = args.drop(2).grouped(2).collect { case Array(a, b) => a -> b }.toSeq
      replacements.foreach((a, b) => say(s"normalising old URI columns: '$a' -> '$b'"))
      def sidecar(uri: String): String =
        val p = HPath(URI(s"$uri/_provenance.json"))
        val fs = p.getFileSystem(conf)
        if !fs.exists(p) then "none"
        else
          val in = fs.open(p)
          try
            val json = String(in.readAllBytes(), "UTF-8")
            val pc = scholarchain.spark.phase6.ProvenanceCounts
            s"inputRecordCount=${pc.sidecarInputRecordCount(json)} inputUris=${pc.sidecarInputUris(json).size}"
          finally in.close()
      def parquetFiles(uri: String): Long =
        val p = HPath(URI(uri))
        val it = p.getFileSystem(conf).listFiles(p, true)
        var n = 0L
        while it.hasNext do if it.next().getPath.getName.endsWith(".parquet") then n += 1
        n
      // A table with no Parquet file (an empty quarantine table) has no schema to infer.
      val (emptyRels, dataRels) = rels
        .filter(newRels.contains)
        .partition(r => parquetFiles(s"$oldBase/$r") == 0 || parquetFiles(s"$newBase/$r") == 0)
      emptyRels.foreach { rel =>
        val (of, nf) = (parquetFiles(s"$oldBase/$rel"), parquetFiles(s"$newBase/$rel"))
        val equal = of == 0 && nf == 0
        if !equal then mismatches += 1
        say(s"$rel sidecar old: ${sidecar(s"$oldBase/$rel")} | new: ${sidecar(s"$newBase/$rel")}")
        say(
          s"$rel parquetFiles old=$of new=$nf ${
              if equal then "EQUAL (both empty, 0 rows)" else "DIFFERENT (one side empty)"
            }"
        )
      }
      for rel <- dataRels do
        val name = rel.split("/").last
        val o0 = spark.read.parquet(s"$oldBase/$rel")
        val o = replacements.foldLeft(o0) { case (d0, (a, b)) =>
          d0.schema.fields
            .filter(f =>
              f.name.endsWith("Uri") && f.dataType == org.apache.spark.sql.types.StringType
            )
            .foldLeft(d0)((d, f) =>
              d.withColumn(
                f.name,
                regexp_replace(
                  col(f.name),
                  Pattern.quote(a),
                  java.util.regex.Matcher.quoteReplacement(b)
                )
              )
            )
        }
        val n = spark.read.parquet(s"$newBase/$rel")
        say(s"$rel sidecar old: ${sidecar(s"$oldBase/$rel")} | new: ${sidecar(s"$newBase/$rel")}")
        val sameCols = o.columns.toSet == n.columns.toSet
        if !sameCols then
          say(
            s"$rel COLUMNS onlyOld=${o.columns.toSet.diff(n.columns.toSet).mkString(",")} onlyNew=${n.columns.toSet.diff(o.columns.toSet).mkString(",")}"
          )
        val (on, nn) = (o.count(), n.count())
        val textCols = if SummaryKeys.contains(name) then Set("summary") else Set.empty[String]
        // Data content is compared over the columns both sides have; extra columns are listed.
        val cols = o.columns.toSeq.filter(n.columns.contains).filterNot(textCols).sorted
        val (oh, nh) = (hash(o, cols), hash(n, cols))
        val equal = on == nn && oh == nh
        val base = s"$rel rows old=$on new=$nn sameColumns=$sameCols hashOld=$oh hashNew=$nh " +
          s"${if equal then "EQUAL" else "DIFFERENT"}${
              if sameCols then "" else " (over common columns)"
            }${if textCols.nonEmpty then " (summary column excluded)" else ""}"
        if !equal then mismatches += 1
        if textCols.isEmpty then say(base)
        else
          val k = SummaryKeys(name) +: Parts
          val j = o
            .select((k.map(col) :+ col("summary").as("o"))*)
            .join(n.select((k.map(col) :+ col("summary").as("n"))*), k, "full_outer")
          val changed = j.where(!(col("o") <=> col("n"))).count()
          val residual = j.where(!(normalise(col("o")) <=> normalise(col("n"))))
          val r = residual.count()
          if r > 0 then mismatches += 1
          say(s"$base textChanged=$changed textDifferentAfterPluralNormalisation=$r")
          j.where(!(col("o") <=> col("n")))
            .limit(1)
            .collect()
            .foreach(x =>
              say(
                s"  example old: ${x.getAs[String]("o").take(300)}\n  example new: ${x.getAs[String]("n").take(300)}"
              )
            )
          residual
            .limit(3)
            .collect()
            .foreach(x =>
              say(s"  RESIDUAL old=${x.getAs[String]("o")} new=${x.getAs[String]("n")}")
            )
      // Sort order inside every file of the rerun's list tables.
      for
        r <- Seq("primary-refined", "secondary-full")
        (t, key) <- Seq(
          "coauthor_supporting_work" -> "edgeId",
          "researcher_max_team_work" -> "researcherId"
        )
        if dirs(s"$newBase/export/$r").contains(t)
      do
        val p = HPath(URI(s"$newBase/export/$r/$t"))
        val it = p.getFileSystem(conf).listFiles(p, true)
        var files = 0
        var unsorted = 0
        var maxFilesPerList = 0L
        while it.hasNext do
          val f = it.next().getPath
          if f.getName.endsWith(".parquet") then
            files += 1
            val d =
              spark.read.parquet(f.toUri.toString).withColumn("seq", monotonically_increasing_id())
            val inv = d
              .withColumn("prev", lag(col(key), 1).over(Window.orderBy("seq")))
              .where(col("prev").isNotNull && col("prev") > col(key))
              .count()
            if inv > 0 then unsorted += 1
        val spread = spark.read
          .parquet(s"$newBase/export/$r/$t")
          .withColumn("f", input_file_name())
          .groupBy((key +: Parts).map(col)*)
          .agg(countDistinct("f").as("files"))
        maxFilesPerList =
          Option(spread.agg(max("files")).head().get(0)).fold(0L)(_.asInstanceOf[Number].longValue)
        val multi = spread.where(col("files") > 1).count()
        say(
          s"sorted $r/$t files=$files filesNotSortedByKey=$unsorted listsSpanningMoreThanOneFile=$multi maxFilesPerList=$maxFilesPerList"
        )
      say(s"tablesDifferent=$mismatches")
    finally spark.stop()
