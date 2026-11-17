package scholarchain.spark.phase6

import org.apache.hadoop.fs.{FileSystem, Path as HPath}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.storage.StorageLevel
import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}

import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.collection.mutable
import scala.util.chaining.scalaUtilChainingOps
import scala.util.control.NonFatal

/** Phase 6 Round 1 runner: job 1 (canonical researchers, works, AUTHORED, Venue, Topic,
  * Institution) and job 2 (temporal weighted coauthorship graph), for each configured
  * `includeProbabilisticMerges` mode.
  *
  * Writes partitioned Parquet under `<output>/tables/<table>/includeProbabilisticMerges=<mode>/`
  * (coauthor edges also by `windowStart`/`windowEnd`), a core `Provenance` sidecar per table, and
  * `<output>/run-manifest.json` with inputs, versions, counts, invariants, and stage metrics. Any
  * hard invariant failure is recorded in the manifest and then fails the run.
  */
object Round1GraphBuild:
  val Stage = "phase06-round1-graph-build"

  final case class Invariant(
      name: String,
      mode: String,
      violations: Long,
      hard: Boolean,
      description: String,
      examples: Seq[String]
  ):
    def passed: Boolean = violations == 0

  def main(args: Array[String]): Unit =
    val cfg =
      Round1Config.parse(args.toSeq).fold(e => { System.err.println(e); sys.exit(2) }, identity)
    val builder = SparkSession
      .builder()
      .appName(Stage)
      .config("spark.sql.shuffle.partitions", cfg.shufflePartitions.toString)
      .config("spark.sql.sources.partitionOverwriteMode", "dynamic")
      .config("spark.serializer", "org.apache.spark.serializer.KryoSerializer")
      .config("spark.sql.session.timeZone", "UTC")
      .config("spark.ui.enabled", "false")
    val spark = cfg.master.fold(builder)(m => builder.master(m)).getOrCreate()
    val ok =
      try run(spark, cfg)
      finally spark.stop()
    if !ok then sys.exit(1)

  /** Runs the build; returns false when a hard invariant failed (the manifest is still written). */
  def run(spark: SparkSession, cfg: Round1Config): Boolean =
    val started = Instant.now()
    val ledger = InputLedger.start()
    val sidecarsWritten = mutable.LinkedHashMap.empty[String, String]
    val stageMetrics = StageMetricsListener()
    val planListener = PlanListener()
    spark.sparkContext.addSparkListener(stageMetrics)
    spark.listenerManager.register(planListener)
    val sc = spark.sparkContext
    val conf = sc.hadoopConfiguration
    def step(name: String): Unit =
      sc.setJobDescription(name)
      println(s"PHASE6 ${Instant.now()} step: $name")
    val counts = mutable.LinkedHashMap.empty[String, ujson.Value]
    def put(k: String, v: ujson.Value): Unit =
      counts(k) = v
      println(s"PHASE6 count $k = ${ujson.write(v)}")
    val invariants = mutable.ArrayBuffer.empty[Invariant]
    def check(name: String, mode: String, df: DataFrame, hard: Boolean, description: String): Long =
      val n = df.count()
      val ex =
        if n == 0 then Nil else df.limit(cfg.exampleLimit).collect().toSeq.map(_.mkString(" | "))
      invariants += Invariant(name, mode, n, hard, description, ex)
      println(s"PHASE6 invariant $name [$mode] violations=$n ${if n == 0 then "PASS" else "FAIL"}")
      n
    def checkValue(
        name: String,
        mode: String,
        violations: Long,
        hard: Boolean,
        description: String,
        ex: Seq[String] = Nil
    ): Unit =
      invariants += Invariant(name, mode, violations, hard, description, ex)
      println(s"PHASE6 invariant $name [$mode] violations=$violations ${
          if violations == 0 then "PASS" else "FAIL"
        }")

    val er = cfg.erRunUri
    val hx = cfg.hadoopExportUri
    val tablesUri = s"${cfg.outputUri}/tables"

    // ---- Input provenance sidecars and file lists ---------------------------------------------
    def readText(uri: String): String =
      val p = HPath(URI(uri))
      val fs = p.getFileSystem(conf)
      val in = fs.open(p)
      try String(in.readAllBytes(), StandardCharsets.UTF_8)
      finally in.close()
    def listFiles(uri: String): Seq[(String, Long)] =
      val p = HPath(URI(uri))
      val fs = p.getFileSystem(conf)
      val it = fs.listFiles(p, true)
      val out = mutable.ArrayBuffer.empty[(String, Long)]
      while it.hasNext do
        val f = it.next()
        val name = f.getPath.getName
        if !name.startsWith(".") then out += ((f.getPath.toUri.toString, f.getLen))
      out.toSeq.sortBy(_._1)
    def sidecar(uri: String): Provenance =
      ledger.read(uri, InputKind.Identity)
      Wire
        .decode[Provenance](readText(uri))
        .fold(e => throw IllegalStateException(s"$uri: $e"), identity)

    step("input provenance")
    val erProv = sidecar(s"$er/resolved-entities/_provenance.json")
    val acceptedProv = sidecar(s"$er/decisions/accepted/_provenance.json")
    val hxProv = sidecar(s"$hx/_provenance.json")
    val inputDirs = Seq(
      s"$er/resolved-entities/researcher-clusters.tsv.gz",
      s"$er/resolved-entities/work-clusters.tsv.gz",
      s"$er/decisions/accepted",
      s"$er/decisions/conflict",
      s"$er/decisions/rejected",
      s"$er/decisions/unresolved",
      s"$hx/author-mention",
      s"$hx/author-paper",
      s"$hx/work",
      s"$hx/team",
      s"$hx/pair-candidate",
      s"$hx/venue",
      s"$hx/topic",
      s"$hx/institution",
      s"$hx/enrichment-mention-institution"
    )
    val inputFiles = inputDirs.flatMap(listFiles)
    // Every input the run reads (finding R6): the three upstream sidecars (identity evidence) and
    // every record input. Every sidecar of this run lists all of them; the input ledger checks at
    // the end that nothing read is missing from this list.
    val declaredInputs = Seq(
      s"$er/resolved-entities/_provenance.json",
      s"$er/decisions/accepted/_provenance.json",
      s"$hx/_provenance.json"
    ) ++ inputDirs
    val runProvenanceBase = Provenance
      .create(
        hxProv.datasetId,
        erProv.manifestVersion,
        erProv.manifestChecksum,
        cfg.configHash,
        Stage,
        cfg.gitCommit,
        declaredInputs,
        Seq(tablesUri),
        0L,
        0L,
        0L,
        Nil,
        Nil
      )
      .fold(e => throw IllegalStateException(s"run provenance: $e"), identity)

    // ---- Decode inputs through core -----------------------------------------------------------
    step("decode accepted decisions")
    val acceptedDec = Inputs.decisions(spark, s"$er/decisions/accepted", "decisions-accepted")
    val conflictDec = Inputs.decisions(spark, s"$er/decisions/conflict", "decisions-conflict")
    step("decode J09 export")
    val mentionsDec = Inputs.mentions(spark, s"$hx/author-mention")
    val authorPaperDec = Inputs.authorPapers(spark, s"$hx/author-paper")
    val workDec = Inputs.works(spark, s"$hx/work")
    val teamDec = Inputs.teams(spark, s"$hx/team")
    val pairDec = Inputs.pairs(spark, s"$hx/pair-candidate")
    val venueDec = Inputs.venues(spark, s"$hx/venue")
    val topicDec = Inputs.topics(spark, s"$hx/topic")
    val institutionDec = Inputs.institutions(spark, s"$hx/institution")
    val mentionInstDec = Inputs.mentionInstitutions(spark, s"$hx/enrichment-mention-institution")
    val decoded = Seq(
      "decisions-accepted" -> acceptedDec,
      "decisions-conflict" -> conflictDec,
      "author-mention" -> mentionsDec,
      "author-paper" -> authorPaperDec,
      "work" -> workDec,
      "team" -> teamDec,
      "pair-candidate" -> pairDec,
      "venue" -> venueDec,
      "topic" -> topicDec,
      "institution" -> institutionDec,
      "enrichment-mention-institution" -> mentionInstDec
    )
    // Checked record counts per input URI go into the run's input ledger (findings M3, R3, R4).
    object inputCounts:
      def update(uri: String, n: Long): Unit = ledger.checkedCount(uri, n)
      def apply(uri: String): Long = ledger.checkedCounts(uri)
    def inputUriOf(name: String): String =
      if name.startsWith("decisions-") then s"$er/decisions/${name.stripPrefix("decisions-")}"
      else s"$hx/$name"
    decoded.foreach { (name, d) =>
      step(s"count decoded $name")
      val decodedRows = d.rows.count()
      inputCounts(inputUriOf(name)) = decodedRows
      put(s"input.$name.decoded", decodedRows)
      check(
        s"core-decode-errors.$name",
        "-",
        d.errors,
        hard = true,
        s"$name lines that core's codec rejects"
      )
    }
    step("count other decision sets")
    Seq("rejected", "unresolved").foreach { set =>
      val uri = s"$er/decisions/$set"
      ledger.read(uri, InputKind.Lines("part-*.jsonl.gz"))
      val lines = spark.read.option("pathGlobFilter", "part-*.jsonl.gz").text(uri).count()
      inputCounts(uri) = lines
      put(s"input.decisions-$set.lines", lines)
    }
    put(
      "input.runIds",
      ujson.Obj.from(
        decoded.map((name, d) =>
          name -> ujson.Arr.from(
            d.rows
              .select(col(if name.startsWith("decisions") then "runId" else "inputRunId"))
              .distinct()
              .collect()
              .map(_.getString(0))
              .sorted
              .map(ujson.Str(_))
          )
        )
      )
    )

    // ---- Decision rules -----------------------------------------------------------------------
    step("classify accepted decisions")
    val accepted = DecisionRules
      .classify(acceptedDec.rows, MatchOutcome.Accepted.wire)
      .persist(StorageLevel.MEMORY_AND_DISK)
    check(
      "decision-path-rule",
      "-",
      accepted
        .where(col("violation").isNotNull)
        .select("violation", "decisionId", "file", "sourceId", "targetId", "rulesFired"),
      hard = true,
      "accepted decisions with zero or several path: entries, an unknown path, an unknown or mismatched kind, a non-ACCEPTED outcome, or a self pair"
    )
    val valid = accepted.where(col("violation").isNull)
    def byKindPath(df: DataFrame, pathCol: String): ujson.Value =
      ujson.Arr.from(
        df.groupBy(col("kind"), col(pathCol))
          .count()
          .orderBy("kind", pathCol)
          .collect()
          .map(r =>
            ujson.Obj("kind" -> r.getString(0), "path" -> r.getString(1), "count" -> r.getLong(2))
          )
      )
    put("decisions.accepted.byKindPath.beforeDedupe", byKindPath(valid, "matchPath"))
    put(
      "decisions.accepted.byFileKindPath.beforeDedupe",
      ujson.Arr.from(
        valid
          .groupBy(substring(col("file"), 1, 6).as("filePrefix"), col("kind"), col("matchPath"))
          .count()
          .orderBy("filePrefix", "kind", "matchPath")
          .collect()
          .map(r =>
            ujson.Obj(
              "file" -> r.getString(0),
              "kind" -> r.getString(1),
              "path" -> r.getString(2),
              "count" -> r.getLong(3)
            )
          )
      )
    )
    step("dedupe accepted decisions")
    val links = DecisionRules.dedupe(valid).persist(StorageLevel.MEMORY_AND_DISK)
    put("decisions.accepted.byKindPath.afterDedupe", byKindPath(links, "matchPath"))
    put(
      "decisions.accepted.duplicates",
      ujson.Arr.from(
        links
          .where(col("rowCount") > 1)
          .groupBy("kind", "matchPath", "pathConflict")
          .agg(count(lit(1)).as("pairs"), sum(col("rowCount") - 1).as("rowsDropped"))
          .orderBy("kind", "matchPath", "pathConflict")
          .collect()
          .map(r =>
            ujson.Obj(
              "kind" -> r.getString(0),
              "keptPath" -> r.getString(1),
              "pathConflict" -> r.getBoolean(2),
              "pairs" -> r.getLong(3),
              "rowsDropped" -> r.getLong(4)
            )
          )
      )
    )
    put(
      "decisions.accepted.pathConflictCombos",
      ujson.Arr.from(
        links
          .where(col("pathConflict"))
          .groupBy(col("kind"), concat_ws("+", col("paths")).as("paths"))
          .count()
          .collect()
          .map(r =>
            ujson.Obj("kind" -> r.getString(0), "paths" -> r.getString(1), "pairs" -> r.getLong(2))
          )
      )
    )
    val conflicts = DecisionRules.classify(conflictDec.rows, MatchOutcome.Conflict.wire)
    check(
      "conflict-decision-shape",
      "-",
      conflicts.where(col("violation").isNotNull).select("violation", "decisionId", "rulesFired"),
      hard = true,
      "conflict decisions that fail the path or kind rule"
    )
    val conflictPairs = DecisionRules
      .dedupe(conflicts.where(col("violation").isNull))
      .persist(StorageLevel.MEMORY_AND_DISK)
    put(
      "decisions.conflict.byKind",
      ujson.Obj.from(
        conflictPairs
          .groupBy("kind")
          .count()
          .collect()
          .map(r => r.getString(0) -> ujson.Num(r.getLong(1).toDouble))
      )
    )

    // ---- Researcher mentions and Phase 5 clusters --------------------------------------------
    step("researcher clusters")
    val rc = Inputs
      .erTsv(
        spark,
        s"$er/resolved-entities/researcher-clusters.tsv.gz",
        Inputs.ResearcherClusterColumns
      )
      .select(
        col("mention_id").as("mentionId"),
        col("cluster_id").as("phase5ClusterId"),
        col("cluster_size").cast("int").as("phase5ClusterSize"),
        col("source").as("tsvSource"),
        col("source_work_key").as("tsvSourceWorkKey"),
        col("position").cast("int").as("tsvPosition")
      )
    inputCounts(s"$er/resolved-entities/researcher-clusters.tsv.gz") = rc.count()
    put(
      "input.researcher-clusters.rows",
      inputCounts(s"$er/resolved-entities/researcher-clusters.tsv.gz")
    )
    val mentionsFull = mentionsDec.rows.join(rc, Seq("mentionId"), "full_outer")
    check(
      "mention-sets-equal",
      "-",
      mentionsFull
        .where(col("phase5ClusterId").isNull || col("workId").isNull)
        .select("mentionId", "phase5ClusterId", "workId"),
      hard = true,
      "mentions in only one of researcher-clusters.tsv.gz and J09 author-mention"
    )
    check(
      "mention-slot-agrees",
      "-",
      mentionsFull
        .where(
          col("phase5ClusterId").isNotNull && col("workId").isNotNull &&
            (col("tsvSource") =!= col("source") || col("tsvSourceWorkKey") =!= col(
              "sourceWorkKey"
            ) || col("tsvPosition") =!= col("position"))
        )
        .select(
          "mentionId",
          "source",
          "tsvSource",
          "sourceWorkKey",
          "tsvSourceWorkKey",
          "position",
          "tsvPosition"
        ),
      hard = true,
      "researcher-clusters rows whose source slot differs from the J09 mention"
    )
    check(
      "mention-one-cluster",
      "-",
      rc.groupBy("mentionId").count().where(col("count") > 1),
      hard = true,
      "mentions listed in more than one Phase 5 cluster"
    )
    val mentions = mentionsDec.rows
      .join(rc.select("mentionId", "phase5ClusterId", "phase5ClusterSize"), Seq("mentionId"))
      .persist(StorageLevel.MEMORY_AND_DISK)
    put("researcher.mentions", mentions.count())
    put("researcher.phase5Clusters", mentions.select("phase5ClusterId").distinct().count())

    step("accepted researcher links vs Phase 5 clusters")
    val clusterOf = mentions.select("mentionId", "phase5ClusterId")
    val researcherLinks = links
      .where(col("kind") === DecisionRules.ResearcherKind)
      .join(
        clusterOf
          .withColumnRenamed("mentionId", "lowId")
          .withColumnRenamed("phase5ClusterId", "lowCluster"),
        Seq("lowId"),
        "left"
      )
      .join(
        clusterOf
          .withColumnRenamed("mentionId", "highId")
          .withColumnRenamed("phase5ClusterId", "highCluster"),
        Seq("highId"),
        "left"
      )
      .withColumn("samePhase5Cluster", col("lowCluster") === col("highCluster"))
      .persist(StorageLevel.MEMORY_AND_DISK)
    check(
      "researcher-link-endpoints-exist",
      "-",
      researcherLinks
        .where(col("lowCluster").isNull || col("highCluster").isNull)
        .select("lowId", "highId", "matchPath"),
      hard = true,
      "accepted researcher pairs whose mention is not in researcher-clusters"
    )
    put(
      "researcher.links.byPathAndPhase5Placement",
      ujson.Arr.from(
        researcherLinks
          .groupBy("matchPath", "samePhase5Cluster")
          .count()
          .orderBy("matchPath", "samePhase5Cluster")
          .collect()
          .map(r =>
            ujson.Obj(
              "path" -> r.getString(0),
              "samePhase5Cluster" -> r.getBoolean(1),
              "pairs" -> r.getLong(2)
            )
          )
      )
    )
    val conflictResearcher = conflictPairs
      .where(col("kind") === DecisionRules.ResearcherKind)
      .select("lowId", "highId", "decisionIds")
    check(
      "conflict-pair-in-one-phase5-cluster",
      "-",
      conflictResearcher
        .join(
          clusterOf
            .withColumnRenamed("mentionId", "lowId")
            .withColumnRenamed("phase5ClusterId", "c1"),
          "lowId"
        )
        .join(
          clusterOf
            .withColumnRenamed("mentionId", "highId")
            .withColumnRenamed("phase5ClusterId", "c2"),
          "highId"
        )
        .where(col("c1") === col("c2")),
      hard = true,
      "researcher CONFLICT pairs that Phase 5 put in one cluster"
    )

    // ---- Works --------------------------------------------------------------------------------
    step("works")
    val wcTsv =
      Inputs.erTsv(spark, s"$er/resolved-entities/work-clusters.tsv.gz", Inputs.WorkClusterColumns)
    inputCounts(s"$er/resolved-entities/work-clusters.tsv.gz") = wcTsv.count()
    put("input.work-clusters.rows", inputCounts(s"$er/resolved-entities/work-clusters.tsv.gz"))
    check(
      "work-one-cluster",
      "-",
      wcTsv
        .select("work_id", "cluster_id")
        .distinct()
        .groupBy("work_id")
        .count()
        .where(col("count") > 1),
      hard = true,
      "work IDs listed in more than one Phase 5 work cluster"
    )
    val recordKeys = workDec.rows.select(col("workId"), col("source"), col("sourceWorkKey"))
    val tsvKeys = wcTsv.select(
      col("work_id").as("workId"),
      col("source"),
      col("source_work_key").as("sourceWorkKey")
    )
    check(
      "work-records-equal",
      "-",
      recordKeys
        .exceptAll(tsvKeys)
        .withColumn("side", lit("J09-only"))
        .unionByName(tsvKeys.exceptAll(recordKeys).withColumn("side", lit("tsv-only"))),
      hard = true,
      "source work records in only one of J09 work and work-clusters.tsv.gz"
    )
    val members = CanonicalGraph.workMembers(wcTsv).persist(StorageLevel.MEMORY_AND_DISK)
    val worksBase =
      CanonicalGraph.canonicalWorks(workDec.rows, members).persist(StorageLevel.MEMORY_AND_DISK)
    put("work.sourceRecords", workDec.rows.count())
    put("work.memberWorkIds", members.count())
    put("work.canonical", worksBase.count())
    put(
      "work.canonicalMergingSeveralWorkIds",
      worksBase.where(size(col("memberWorkIds")) > 1).count()
    )
    put(
      "work.canonicalWithSeveralSourceRecords",
      worksBase.where(col("sourceRecordCount") > 1).count()
    )
    put(
      "work.sourceRecordsSharingAWorkId",
      recordKeys
        .groupBy("workId")
        .count()
        .where(col("count") > 1)
        .agg(sum("count"))
        .head()
        .get(0) match { case null => 0L; case v => v.asInstanceOf[Long] }
    )
    put("work.undated", worksBase.where(col("year").isNull).count())
    put("work.yearConflict", worksBase.where(col("yearConflict")).count())
    check(
      "work-id-unique",
      "-",
      worksBase.groupBy("workId").count().where(col("count") > 1),
      hard = true,
      "canonical work IDs that occur more than once"
    )
    val wcl = members.select("workId", "phase5WorkClusterId")
    val workLinks = links
      .where(col("kind") === DecisionRules.WorkKind)
      .join(
        wcl
          .withColumnRenamed("workId", "lowId")
          .withColumnRenamed("phase5WorkClusterId", "lowCluster"),
        Seq("lowId"),
        "left"
      )
      .join(
        wcl
          .withColumnRenamed("workId", "highId")
          .withColumnRenamed("phase5WorkClusterId", "highCluster"),
        Seq("highId"),
        "left"
      )
      .withColumn("samePhase5Cluster", col("lowCluster") === col("highCluster"))
    check(
      "work-link-endpoints-exist",
      "-",
      workLinks
        .where(col("lowCluster").isNull || col("highCluster").isNull)
        .select("lowId", "highId"),
      hard = true,
      "accepted work pairs whose work ID is not in work-clusters"
    )
    put(
      "work.links.byPathAndPhase5Placement",
      ujson.Arr.from(
        workLinks
          .groupBy("matchPath", "samePhase5Cluster")
          .count()
          .orderBy("matchPath", "samePhase5Cluster")
          .collect()
          .map(r =>
            ujson.Obj(
              "path" -> r.getString(0),
              "samePhase5Cluster" -> r.getBoolean(1),
              "pairs" -> r.getLong(2)
            )
          )
      )
    )
    put(
      "work.links.crossCluster.examples",
      ujson.Arr.from(
        workLinks
          .where(!col("samePhase5Cluster"))
          .limit(cfg.exampleLimit)
          .collect()
          .map(r =>
            ujson.Str(
              s"${r.getAs[String]("lowId")} ${r.getAs[String]("highId")} ${r.getAs[String]("matchPath")}"
            )
          )
      )
    )

    // ---- Venue, Topic, Institution (mode independent) ----------------------------------------
    step("venue topic institution")
    def writeTable(
        name: String,
        df: DataFrame,
        partitionCols: Seq[String],
        provInputs: Seq[String],
        rejected: Long = 0L,
        rejectedUri: Option[String] = None
    ): Long =
      step(s"write $name")
      val uri = s"$tablesUri/$name"
      val back = TableIO.writeAndReadBack(spark, df, uri, partitionCols)
      val n = back.count()
      val sumHash = back
        .select(
          sum(
            xxhash64(back.columns.toSeq.filterNot(partitionCols.contains).map(col)*)
              .cast("decimal(38,0)")
          )
        )
        .head()
        .get(0)
      val parts = listFiles(uri).count(_._1.endsWith(".parquet"))
      put(
        s"table.$name",
        ujson.Obj(
          "rows" -> n,
          "parquetFiles" -> parts,
          "contentHashSum" -> String.valueOf(sumHash),
          "uri" -> uri,
          // The inputs this table is mainly derived from (a lineage note, not the sidecar list:
          // every sidecar lists all run inputs, finding R6).
          "mainInputs" -> ujson.Arr.from(provInputs.map(ujson.Str(_)))
        )
      )
      // Run-level rule (finding R3): all record inputs of the run, counted by the run itself.
      // The end-of-run audit compares the written value with an independent recount (R4).
      val inputRecordCount = ledger.checkedCounts.view
        .filterKeys(u => declaredInputs.contains(u) && ProvenanceCounts.isRecordInput(u))
        .values
        .sum
      val prov = Provenance
        .create(
          runProvenanceBase.datasetId,
          runProvenanceBase.manifestVersion,
          runProvenanceBase.manifestChecksum,
          cfg.configHash,
          s"$Stage/$name",
          cfg.gitCommit,
          declaredInputs,
          Seq(uri),
          inputRecordCount,
          n,
          rejected,
          rejectedUri.toSeq,
          Nil
        )
        .fold(e => throw IllegalStateException(s"$name provenance: $e"), identity)
      writeText(s"$uri/_provenance.json", Wire.encode(prov))
      sidecarsWritten(name) = s"$uri/_provenance.json"
      n
    def writeText(uri: String, text: String): Unit =
      val p = HPath(URI(uri))
      val fs = p.getFileSystem(conf)
      val out = fs.create(p, true)
      try out.write(text.getBytes(StandardCharsets.UTF_8))
      finally out.close()

    val venues = venueDec.rows.persist(StorageLevel.MEMORY_AND_DISK)
    val topics = topicDec.rows.persist(StorageLevel.MEMORY_AND_DISK)
    val institutions = institutionDec.rows.persist(StorageLevel.MEMORY_AND_DISK)
    check(
      "venue-id-unique",
      "-",
      venues.groupBy("venueId").count().where(col("count") > 1),
      hard = true,
      "venue IDs that occur more than once"
    )
    check(
      "topic-id-unique",
      "-",
      topics.groupBy("topicId").count().where(col("count") > 1),
      hard = true,
      "topic IDs that occur more than once"
    )
    check(
      "institution-id-unique",
      "-",
      institutions.groupBy("institutionId").count().where(col("count") > 1),
      hard = true,
      "institution IDs that occur more than once"
    )
    def bySource(df: DataFrame): ujson.Value =
      ujson.Obj.from(
        df.groupBy("source")
          .count()
          .orderBy("source")
          .collect()
          .map(r => r.getString(0) -> ujson.Num(r.getLong(1).toDouble))
      )
    put("gaps.venue.rowsBySource", bySource(venues))
    put("gaps.topic.rowsBySource", bySource(topics))
    put("gaps.institution.rowsBySource", bySource(institutions))
    put(
      "gaps.work.coverageBySource",
      ujson.Arr.from(
        workDec.rows
          .groupBy("source")
          .agg(
            count(lit(1)).as("records"),
            count(col("venueId")).as("withVenue"),
            sum(when(size(col("topicIds")) > 0, 1).otherwise(0)).as("withTopic"),
            count(col("year")).as("withYear")
          )
          .orderBy("source")
          .collect()
          .map(r =>
            ujson.Obj(
              "source" -> r.getString(0),
              "records" -> r.getLong(1),
              "withVenue" -> r.getLong(2),
              "withTopic" -> r.getLong(3),
              "withYear" -> r.getLong(4)
            )
          )
      )
    )
    put(
      "gaps.mention.institutionCoverageBySource",
      ujson.Arr.from(
        mentions
          .join(
            mentionInstDec.rows.select("mentionId").distinct().withColumn("linked", lit(1)),
            Seq("mentionId"),
            "left"
          )
          .groupBy("source")
          .agg(count(lit(1)).as("mentions"), count(col("linked")).as("withInstitution"))
          .orderBy("source")
          .collect()
          .map(r =>
            ujson.Obj(
              "source" -> r.getString(0),
              "mentions" -> r.getLong(1),
              "withInstitution" -> r.getLong(2)
            )
          )
      )
    )
    val pubIn = CanonicalGraph.publishedIn(worksBase, venues)
    val hasTop = CanonicalGraph.hasTopic(worksBase, topics)
    val mode0 = Seq("-")
    writeTable("venue", venues, Nil, Seq(s"$hx/venue"))
    writeTable("topic", topics, Nil, Seq(s"$hx/topic"))
    writeTable("institution", institutions, Nil, Seq(s"$hx/institution"))
    writeTable("work_member", members, Nil, Seq(s"$er/resolved-entities/work-clusters.tsv.gz"))
    writeTable(
      "accepted_link",
      links.drop("pathRank").withColumn("kindPartition", col("kind")),
      Seq("kindPartition"),
      Seq(s"$er/decisions/accepted")
    )
    val pubInQ =
      writeTable("published_in_quarantine", pubIn.quarantine, Nil, Seq(s"$hx/work", s"$hx/venue"))
    writeTable(
      "published_in",
      pubIn.edges,
      Nil,
      Seq(s"$hx/work", s"$hx/venue"),
      pubInQ,
      Some(s"$tablesUri/published_in_quarantine")
    )
    val hasTopQ =
      writeTable("has_topic_quarantine", hasTop.quarantine, Nil, Seq(s"$hx/work", s"$hx/topic"))
    writeTable(
      "has_topic",
      hasTop.edges,
      Nil,
      Seq(s"$hx/work", s"$hx/topic"),
      hasTopQ,
      Some(s"$tablesUri/has_topic_quarantine")
    )
    checkValue(
      "published-in-dangling",
      "-",
      pubInQ,
      hard = false,
      "PUBLISHED_IN rows whose venue is not a Venue node (quarantined)"
    )
    checkValue(
      "has-topic-dangling",
      "-",
      hasTopQ,
      hard = false,
      "HAS_TOPIC rows whose topic is not a Topic node (quarantined)"
    )

    // ---- Pair completeness: J08 pairs vs teams and vs a self-join of author-paper -------------
    step("pair completeness")
    val expectedPairs = teamDec.rows
      .agg(
        sum((col("teamSize").cast("long") * (col("teamSize").cast("long") - 1)) / 2).cast("long")
      )
      .head()
      .getLong(0)
    val pairRows = pairDec.rows.persist(StorageLevel.MEMORY_AND_DISK)
    val pairCount = pairRows.count()
    put("pairs.sourcePairs", pairCount)
    put("pairs.expectedFromTeams", expectedPairs)
    checkValue(
      "pairs-complete-vs-teams",
      "-",
      math.abs(pairCount - expectedPairs),
      hard = true,
      "|pair-candidate rows - sum over teams of n(n-1)/2|"
    )
    val ap = authorPaperDec.rows.select("source", "sourceWorkKey", "position")
    val selfJoin = ap
      .as("a")
      .join(ap.as("b"), Seq("source", "sourceWorkKey"))
      .where(col("a.position") < col("b.position"))
      .select(
        col("source"),
        col("sourceWorkKey"),
        col("a.position").as("leftPosition"),
        col("b.position").as("rightPosition")
      )
    val fromPairs = pairRows.select("source", "sourceWorkKey", "leftPosition", "rightPosition")
    check(
      "pairs-equal-author-paper-self-join",
      "-",
      fromPairs
        .exceptAll(selfJoin)
        .withColumn("side", lit("pair-only"))
        .unionByName(selfJoin.exceptAll(fromPairs).withColumn("side", lit("self-join-only"))),
      hard = true,
      "slot pairs in only one of J09 pair-candidate and the author-paper self-join on (source, sourceWorkKey)"
    )
    put("pairs.oversizeTeamPairs", pairRows.where(col("oversizeTeam")).count())
    put("pairs.sameAuthorKeyPairs", pairRows.where(col("sameAuthorKey")).count())

    // ---- Per-mode build -------------------------------------------------------------------------
    val modeSummaries = mutable.LinkedHashMap.empty[String, ujson.Value]
    val researcherMentions = mentions.select(
      "mentionId",
      "phase5ClusterId",
      "source",
      "orcid",
      "sourceAuthorKey",
      "rawName"
    )
    val researcherLinksIntra = researcherLinks.where(col("samePhase5Cluster"))
    for includeProb <- cfg.includeProbabilisticMerges do
      val mode = includeProb.toString
      val withMode = (df: DataFrame) =>
        df.withColumn("includeProbabilisticMerges", lit(includeProb))
      val modeCols = Seq("includeProbabilisticMerges")
      step(s"[$mode] refine clusters")
      val mergePairs =
        if includeProb then researcherLinksIntra.select("lowId", "highId")
        else
          researcherLinksIntra
            .where(col("matchPath").isin(DecisionRules.MergingPaths.toSeq.map(_.wire)*))
            .select("lowId", "highId")
      val assigned = RefinedClustering
        .refine(spark, researcherMentions, mergePairs, cfg.shufflePartitions)
        .persist(StorageLevel.MEMORY_AND_DISK)
      put(s"[$mode] cluster.assignedMentions", assigned.count())
      check(
        "refined-spans-one-phase5-cluster",
        mode,
        assigned
          .groupBy("refinedKey")
          .agg(countDistinct("phase5ClusterId").as("n"))
          .where(col("n") > 1),
        hard = true,
        "refined clusters that span two Phase 5 clusters"
      )
      check(
        "researcher-id-unique",
        mode,
        assigned
          .groupBy("researcherId")
          .agg(countDistinct("refinedKey").as("n"))
          .where(col("n") > 1),
        hard = true,
        "researcher IDs shared by two refined clusters"
      )
      check(
        "mention-assigned-once",
        mode,
        assigned.groupBy("mentionId").count().where(col("count") > 1),
        hard = true,
        "mentions assigned to more than one researcher"
      )
      if includeProb then
        check(
          "phase5-clusters-reproduced",
          mode,
          assigned
            .groupBy("phase5ClusterId")
            .agg(countDistinct("refinedKey").as("n"))
            .where(col("n") > 1),
          hard = true,
          "Phase 5 clusters that the full-mode components split (all intra-cluster accepts must reproduce them)"
        )
      val rid = assigned.select("mentionId", "researcherId")
      check(
        "conflict-pair-shares-researcher",
        mode,
        RefinedClustering.conflictsSharingResearcher(conflictResearcher, rid),
        hard = true,
        "researcher CONFLICT pairs whose two mentions resolve to one researcher"
      )
      val comp = assigned
        .select("refinedKey", "phase5ClusterId", "componentSize")
        .distinct()
        .persist(StorageLevel.MEMORY_AND_DISK)
      val compCount = comp.count()
      val phase5Parts = comp
        .groupBy("phase5ClusterId")
        .agg(
          count(lit(1)).as("parts"),
          sum("componentSize").as("size"),
          max("componentSize").as("largestPart")
        )
      val split = phase5Parts.where(col("parts") > 1)
      put(
        s"[$mode] cluster.summary",
        ujson.Obj(
          "researchers" -> compCount,
          "singletons" -> comp.where(col("componentSize") === 1).count(),
          "largest" -> comp.agg(max("componentSize")).head().getInt(0),
          "phase5ClustersSplit" -> split.count(),
          "mentionsMoved" -> String.valueOf(
            split.agg(sum(col("size") - col("largestPart"))).head().get(0)
          ),
          "partsFromSplitClusters" -> String.valueOf(split.agg(sum("parts")).head().get(0))
        )
      )
      put(
        s"[$mode] cluster.sizeDistribution",
        ujson.Arr.from(
          comp
            .groupBy(RefinedClustering.bucketOf(col("componentSize")).as("bucket"))
            .agg(count(lit(1)).as("clusters"), sum("componentSize").as("members"))
            .collect()
            .sortBy(r => RefinedClustering.Buckets.indexWhere(_._1 == r.getString(0)))
            .map(r =>
              ujson.Obj(
                "bucket" -> r.getString(0),
                "clusters" -> r.getLong(1),
                "members" -> r.getLong(2)
              )
            )
        )
      )
      put(
        s"[$mode] researcher.anchorKind",
        ujson.Obj.from(
          assigned
            .select("refinedKey", "anchorKind")
            .distinct()
            .groupBy("anchorKind")
            .count()
            .collect()
            .map(r => r.getString(0) -> ujson.Num(r.getLong(1).toDouble))
        )
      )
      put(
        s"[$mode] researcher.invalidAnchors",
        String.valueOf(assigned.agg(sum("invalidAnchorCount")).head().get(0))
      )

      step(s"[$mode] mention map and authored")
      val mentionMap = CanonicalGraph
        .mentionResearchers(assigned, mentionsDec.rows)
        .persist(StorageLevel.MEMORY_AND_DISK)
      check(
        "mention-has-researcher",
        mode,
        mentionMap.where(col("researcherId").isNull).select("mentionId"),
        hard = true,
        "mentions without a researcher"
      )
      val auth = CanonicalGraph.authored(authorPaperDec.rows, mentionMap, members, worksBase)
      val authoredEdges = auth.edges.persist(StorageLevel.MEMORY_AND_DISK)
      val authQ = auth.quarantine.persist(StorageLevel.MEMORY_AND_DISK)
      put(
        s"[$mode] authored.quarantineByReason",
        ujson.Obj.from(
          authQ
            .groupBy("quarantineReason")
            .count()
            .collect()
            .map(r => r.getString(0) -> ujson.Num(r.getLong(1).toDouble))
        )
      )
      put(
        s"[$mode] authored.multipleSlotsOnOneSourceRecord",
        authoredEdges.where(col("multipleSlotsOnOneSourceRecord")).count()
      )
      put(
        s"[$mode] authored.severalSourceRecords",
        authoredEdges.where(col("sourceRecordCount") > 1).count()
      )
      val authQn = authQ.count()
      checkValue(
        "authored-quarantined",
        mode,
        authQn,
        hard = false,
        "author-paper rows quarantined because a node is missing",
        authQ.limit(cfg.exampleLimit).collect().toSeq.map(_.mkString(" | "))
      )
      check(
        "authored-edge-id-unique",
        mode,
        authoredEdges.groupBy("edgeId").count().where(col("count") > 1),
        hard = true,
        "AUTHORED edge IDs that occur more than once"
      )

      step(s"[$mode] affiliations and researchers")
      val aff = CanonicalGraph.affiliatedWith(mentionInstDec.rows, mentionMap, institutions)
      val affEdges = aff.edges.persist(StorageLevel.MEMORY_AND_DISK)
      val researchers = CanonicalGraph
        .researchers(assigned, authoredEdges, affEdges)
        .persist(StorageLevel.MEMORY_AND_DISK)
      check(
        "authored-dangling",
        mode,
        authoredEdges
          .join(researchers.select("researcherId"), Seq("researcherId"), "left_anti")
          .select("researcherId", "workId")
          .unionByName(
            authoredEdges
              .join(worksBase.select("workId"), Seq("workId"), "left_anti")
              .select("researcherId", "workId")
          ),
        hard = true,
        "AUTHORED edges whose researcher or work node is missing"
      )

      step(s"[$mode] work stats")
      val workStats = CanonicalGraph.workTeamStats(authoredEdges, teamDec.rows, members)
      val worksMode =
        worksBase.join(workStats, Seq("workId"), "left").persist(StorageLevel.MEMORY_AND_DISK)
      put(
        s"[$mode] work.researchersExceedLargestSourceTeam",
        worksMode.where(col("researchersExceedLargestSourceTeam")).count()
      )
      put(
        s"[$mode] work.withoutAuthors",
        worksMode.where(coalesce(col("distinctResearcherCount"), lit(0L)) === 0).count()
      )

      step(s"[$mode] possible-same links")
      val notMerged = researcherLinks
        .where(
          !col("samePhase5Cluster") || !col("matchPath").isin(
            DecisionRules.MergingPaths.toSeq.map(_.wire)*
          ) && lit(!includeProb)
        )
        .withColumn(
          "reason",
          when(!col("samePhase5Cluster"), lit("cross-phase5-cluster")).otherwise(
            concat(col("matchPath"), lit("-not-merged"))
          )
        )
        .join(
          rid
            .withColumnRenamed("mentionId", "lowId")
            .withColumnRenamed("researcherId", "lowResearcherId"),
          "lowId"
        )
        .join(
          rid
            .withColumnRenamed("mentionId", "highId")
            .withColumnRenamed("researcherId", "highResearcherId"),
          "highId"
        )
        .withColumn("sameResearcher", col("lowResearcherId") === col("highResearcherId"))
        .select(
          col("lowId").as("lowMentionId"),
          col("highId").as("highMentionId"),
          col("matchPath"),
          col("reason"),
          col("decisionIds"),
          col("lowResearcherId"),
          col("highResearcherId"),
          col("sameResearcher"),
          col("lowCluster").as("lowPhase5ClusterId"),
          col("highCluster").as("highPhase5ClusterId")
        )
        .persist(StorageLevel.MEMORY_AND_DISK)
      put(
        s"[$mode] possibleSame.byReason",
        ujson.Arr.from(
          notMerged
            .groupBy("reason", "sameResearcher")
            .count()
            .orderBy("reason", "sameResearcher")
            .collect()
            .map(r =>
              ujson.Obj(
                "reason" -> r.getString(0),
                "sameResearcher" -> r.getBoolean(1),
                "pairs" -> r.getLong(2)
              )
            )
        )
      )

      step(s"[$mode] coauthor pairs")
      val mapped = CoauthorGraph.mapPairs(pairRows, mentionMap, members, worksBase)
      val mappedOk = mapped.pairs.persist(StorageLevel.MEMORY_AND_DISK)
      val pairQ = mapped.quarantine.persist(StorageLevel.MEMORY_AND_DISK)
      val pairQn = pairQ.count()
      checkValue(
        "coauthor-pairs-quarantined",
        mode,
        pairQn,
        hard = false,
        "source pairs quarantined because a mention or work does not map",
        pairQ.limit(cfg.exampleLimit).collect().toSeq.map(_.mkString(" | "))
      )
      val selfPairs = mappedOk.where(col("isSelfPair"))
      val selfN = selfPairs.count()
      put(s"[$mode] coauthor.selfPairsDropped", selfN)
      put(
        s"[$mode] coauthor.selfPairsDropped.sameAuthorKey",
        selfPairs.where(col("sameAuthorKey")).count()
      )
      val nonSelf = mappedOk.where(!col("isSelfPair"))
      val nonSelfN = nonSelf.count()
      val pairWork = CoauthorGraph.pairWorks(nonSelf).persist(StorageLevel.MEMORY_AND_DISK)
      val pairWorkN = pairWork.count()
      put(s"[$mode] coauthor.sourcePairsMapped", mappedOk.count())
      put(s"[$mode] coauthor.nonSelfSourcePairs", nonSelfN)
      put(s"[$mode] coauthor.pairWorkRows", pairWorkN)
      put(s"[$mode] coauthor.duplicateSourcePairsAggregated", nonSelfN - pairWorkN)
      put(
        s"[$mode] coauthor.distinctPairsAllYears",
        pairWork.select("lowResearcherId", "highResearcherId").distinct().count()
      )
      put(
        s"[$mode] coauthor.undatedPairWorkRowsExcluded",
        pairWork.where(col("year").isNull).count()
      )
      put(
        s"[$mode] coauthor.undatedWorksExcluded",
        pairWork.where(col("year").isNull).select("workId").distinct().count()
      )
      val perResearcher = pairWork
        .select(col("lowResearcherId").as("researcherId"), col("workId"))
        .unionByName(pairWork.select(col("highResearcherId").as("researcherId"), col("workId")))
        .distinct()
        .groupBy("researcherId")
        .count()
      val longest = perResearcher.orderBy(col("count").desc, col("researcherId")).head()
      put(
        s"[$mode] coauthor.longestResearcherWorkList",
        ujson.Obj("researcherId" -> longest.getString(0), "works" -> longest.getLong(1))
      )
      val longestAll = authoredEdges
        .groupBy("researcherId")
        .count()
        .orderBy(col("count").desc, col("researcherId"))
        .head()
      put(
        s"[$mode] authored.longestResearcherWorkList",
        ujson.Obj("researcherId" -> longestAll.getString(0), "works" -> longestAll.getLong(1))
      )

      step(s"[$mode] coauthor edges")
      val edgesNoUri = CoauthorGraph.windowEdges(
        pairWork,
        cfg.windows,
        cfg.policyVersion,
        cfg.representativeWorkCap
      )
      val supportingUri = s"$tablesUri/coauthor_supporting_work"
      val edges = edgesNoUri
        .withColumn(
          "supportingWorksUri",
          concat(
            lit(s"$supportingUri/includeProbabilisticMerges=$mode/windowStart="),
            col("windowStart"),
            lit("/windowEnd="),
            col("windowEnd"),
            lit("#edgeId="),
            col("edgeId")
          )
        )
        .persist(StorageLevel.MEMORY_AND_DISK)
      put(
        s"[$mode] coauthor.edgesByWindow",
        ujson.Arr.from(
          edges
            .groupBy("windowStart", "windowEnd")
            .agg(
              count(lit(1)).as("edges"),
              max("jointPublicationCount").as("maxJoint"),
              sum("jointPublicationCount").as("sumJoint")
            )
            .orderBy("windowStart", "windowEnd")
            .collect()
            .map(r =>
              ujson.Obj(
                "windowStart" -> r.getInt(0),
                "windowEnd" -> r.getInt(1),
                "edges" -> r.getLong(2),
                "maxJointPublicationCount" -> r.getLong(3),
                "sumJointPublicationCount" -> r.getLong(4)
              )
            )
        )
      )
      val rids = researchers.select("researcherId")
      check(
        "coauthor-dangling",
        mode,
        edges
          .join(
            rids.withColumnRenamed("researcherId", "lowResearcherId"),
            Seq("lowResearcherId"),
            "left_anti"
          )
          .select("edgeId")
          .unionByName(
            edges
              .join(
                rids.withColumnRenamed("researcherId", "highResearcherId"),
                Seq("highResearcherId"),
                "left_anti"
              )
              .select("edgeId")
          ),
        hard = true,
        "coauthor edges with an endpoint that is not a Researcher node"
      )
      check(
        "coauthor-canonical-order",
        mode,
        edges
          .where(col("lowResearcherId") >= col("highResearcherId"))
          .select("edgeId", "lowResearcherId", "highResearcherId"),
        hard = true,
        "coauthor edges that are self-pairs or not in canonical order"
      )
      check(
        "coauthor-edge-id-unique",
        mode,
        edges.groupBy("edgeId").count().where(col("count") > 1),
        hard = true,
        "coauthor edge IDs that occur more than once"
      )
      val prov = runProvenanceBase
      val cap = cfg.representativeWorkCap
      val contractFailures = edges
        .select(
          "edgeId",
          "lowResearcherId",
          "highResearcherId",
          "windowStart",
          "windowEnd",
          "policyVersion",
          "jointPublicationCount",
          "firstCollaborationYear",
          "lastCollaborationYear",
          "weight",
          "representativeWorkIds"
        )
        .rdd
        .flatMap(r => Round1GraphBuild.coauthorContract(r, cap, prov))
      val cfN = contractFailures.count()
      checkValue(
        "coauthor-core-contract",
        mode,
        cfN,
        hard = true,
        "coauthor edges rejected by core CoauthorEdge.validateWithCap",
        contractFailures.take(cfg.exampleLimit).toSeq
      )
      val rFailures = researchers
        .select(
          "researcherId",
          "displayName",
          "anchorSource",
          "anchorKey",
          "orcid",
          "mentionIds",
          "institutionIds"
        )
        .rdd
        .flatMap(r => Round1GraphBuild.researcherContract(r, prov))
      val rfN = rFailures.count()
      checkValue(
        "researcher-core-contract",
        mode,
        rfN,
        hard = true,
        "researchers rejected by core CanonicalResearcher validation",
        rFailures.take(cfg.exampleLimit).toSeq
      )
      val supporting = CoauthorGraph.supportingWorks(pairWork, edges, cfg.windows)

      step(s"[$mode] write tables")
      val inputsJ1 = Seq(
        s"$er/resolved-entities/researcher-clusters.tsv.gz",
        s"$er/decisions/accepted",
        s"$hx/author-mention"
      )
      writeTable(
        "researcher",
        withMode(researchers),
        modeCols,
        inputsJ1 :+ s"$hx/enrichment-mention-institution"
      )
      writeTable("resolves_to", withMode(mentionMap), modeCols, inputsJ1)
      writeTable(
        "work",
        withMode(worksMode),
        modeCols,
        Seq(s"$hx/work", s"$hx/team", s"$er/resolved-entities/work-clusters.tsv.gz")
      )
      val aq =
        writeTable("authored_quarantine", withMode(authQ), modeCols, Seq(s"$hx/author-paper"))
      writeTable(
        "authored",
        withMode(authoredEdges)
          .repartition(cfg.shufflePartitions, col("researcherId"))
          .sortWithinPartitions("researcherId", "workId"),
        modeCols,
        Seq(s"$hx/author-paper", s"$er/resolved-entities/work-clusters.tsv.gz"),
        aq,
        Some(s"$tablesUri/authored_quarantine")
      )
      val affQ = writeTable(
        "affiliated_with_quarantine",
        withMode(aff.quarantine),
        modeCols,
        Seq(s"$hx/enrichment-mention-institution")
      )
      writeTable(
        "affiliated_with",
        withMode(affEdges),
        modeCols,
        Seq(s"$hx/enrichment-mention-institution", s"$hx/institution"),
        affQ,
        Some(s"$tablesUri/affiliated_with_quarantine")
      )
      writeTable("possible_same", withMode(notMerged), modeCols, Seq(s"$er/decisions/accepted"))
      val pq = writeTable(
        "coauthor_pair_quarantine",
        withMode(pairQ),
        modeCols,
        Seq(s"$hx/pair-candidate")
      )
      writeTable(
        "coauthor_pair_work",
        withMode(pairWork),
        modeCols,
        Seq(s"$hx/pair-candidate"),
        pq + selfN,
        Some(s"$tablesUri/coauthor_pair_quarantine")
      )
      writeTable(
        "coauthor_edge",
        withMode(edges),
        modeCols ++ Seq("windowStart", "windowEnd"),
        Seq(s"$hx/pair-candidate")
      )
      writeTable(
        "coauthor_supporting_work",
        withMode(supporting),
        modeCols ++ Seq("windowStart", "windowEnd"),
        Seq(s"$hx/pair-candidate")
      )
      Seq(
        assigned,
        comp,
        mentionMap,
        authoredEdges,
        authQ,
        affEdges,
        researchers,
        worksMode,
        notMerged,
        mappedOk,
        pairQ,
        pairWork,
        edges
      ).foreach(_.unpersist())
      modeSummaries(mode) = ujson.Str("done")

    // ---- Manifest -------------------------------------------------------------------------------
    step("provenance audit")
    val (audits, recountTotal) =
      ProvenanceCounts.audit(spark, ledger, declaredInputs, sidecarsWritten.toSeq, readText)
    audits.foreach(a =>
      checkValue(
        a.name,
        "-",
        a.violations,
        hard = true,
        a.description,
        a.examples.take(cfg.exampleLimit)
      )
    )
    put("provenance.inputRecordCountRecount", recountTotal)
    step("manifest")
    val hardFailures = invariants.filter(i => i.hard && !i.passed)
    val stages = stageMetrics.stages
    writeText(
      s"${cfg.outputUri}/stage-metrics.tsv",
      (StageMetricsListener.Header +: stages.map(StageMetricsListener.tsv)).mkString("\n") + "\n"
    )
    writeText(
      s"${cfg.outputUri}/physical-plans.txt",
      planListener.all.map((d, p) => s"===== $d\n$p\n").mkString("\n")
    )
    val scheme = Option(URI(cfg.outputUri).getScheme).getOrElse("none")
    val manifest = ujson.Obj(
      "stage" -> Stage,
      "status" -> (if hardFailures.isEmpty then "COMPLETE" else "FAILED"),
      "startedAt" -> started.toString,
      "finishedAt" -> Instant.now().toString,
      "runId" -> runProvenanceBase.runId.value,
      "configHash" -> cfg.configHash,
      "params" -> ujson.Obj.from(cfg.params.toSeq.sortBy(_._1).map((k, v) => k -> ujson.Str(v))),
      "gitCommit" -> cfg.gitCommit,
      "gitDirty" -> cfg.gitDirty,
      "versions" -> ujson
        .Obj(
          "spark" -> spark.version,
          "scalaLibrary" -> scala.util.Properties.versionNumberString,
          "scala3Library" -> Option(
            scala.runtime.LazyVals.getClass.getPackage.getImplementationVersion
          ).getOrElse("unknown"),
          "java" -> sys.props("java.version"),
          "javaVendor" -> sys.props("java.vendor"),
          "master" -> sc.master,
          "defaultParallelism" -> sc.defaultParallelism,
          "shufflePartitions" -> spark.conf.get("spark.sql.shuffle.partitions"),
          "driverMaxHeapMiB" -> Runtime.getRuntime.maxMemory / 1048576,
          "availableProcessors" -> Runtime.getRuntime.availableProcessors
        )
        .tap(o => RunVersions.fields(spark).foreach((k, v) => o(k) = v)),
      "provenanceRule" -> ProvenanceCounts.Rule,
      "pathScheme" -> scheme,
      "inputs" -> ujson.Obj(
        "erRunUri" -> er,
        "erRunId" -> erProv.runId.value,
        "erAcceptedRunId" -> acceptedProv.runId.value,
        "hadoopExportUri" -> hx,
        "hadoopExportRunId" -> hxProv.runId.value,
        "datasetId" -> hxProv.datasetId,
        "manifestVersion" -> erProv.manifestVersion.getOrElse(""),
        "manifestChecksum" -> erProv.manifestChecksum.getOrElse(""),
        "files" -> ujson.Arr.from(inputFiles.map((u, n) => ujson.Obj("uri" -> u, "bytes" -> n)))
      ),
      "outputUri" -> cfg.outputUri,
      "tablesUri" -> tablesUri,
      "windows" -> ujson.Arr.from(
        cfg.windows.map(w => ujson.Obj("startYear" -> w.startYear, "endYear" -> w.endYear))
      ),
      "windowInclusionRule" -> "a joint publication is in window [start, end] when its canonical work year y satisfies start <= y <= end; works without a year are in no window",
      "counts" -> ujson.Obj.from(counts.toSeq),
      "invariants" -> ujson.Arr.from(
        invariants
          .filterNot(i => ConstructionGuards.isGuard(i.name, i.mode))
          .map(i =>
            ujson.Obj(
              "name" -> i.name,
              "mode" -> i.mode,
              "violations" -> i.violations,
              "hard" -> i.hard,
              "result" -> (if i.passed then "PASS" else "FAIL"),
              "description" -> i.description,
              "examples" -> ujson.Arr.from(i.examples.map(ujson.Str(_)))
            )
          )
      ),
      "constructionGuards" -> ujson.Arr.from(
        invariants
          .filter(i => ConstructionGuards.isGuard(i.name, i.mode))
          .map(i =>
            ujson.Obj(
              "name" -> i.name,
              "mode" -> i.mode,
              "kind" -> "construction-guard",
              "violations" -> i.violations,
              "result" -> (if i.passed then "PASS" else "FAIL"),
              "whyItCannotFail" -> ConstructionGuards.reason(i.name)
            )
          )
      ),
      "joinAndExchangeOperators" -> ujson.Obj.from(
        planListener.operatorCounts.map((k, v) => k -> ujson.Num(v.toDouble))
      ),
      "stageMetricsUri" -> s"${cfg.outputUri}/stage-metrics.tsv",
      "longestStageMs" -> stages.map(_.durationMs).maxOption.getOrElse(0L),
      "totalShuffleReadBytes" -> stages.map(_.shuffleReadBytes).sum,
      "totalShuffleWriteBytes" -> stages.map(_.shuffleWriteBytes).sum
    )
    writeText(s"${cfg.outputUri}/run-manifest.json", ujson.write(manifest, indent = 2) + "\n")
    println(
      s"PHASE6 manifest written: ${cfg.outputUri}/run-manifest.json status=${manifest("status").str}"
    )
    hardFailures.foreach(i =>
      System.err.println(
        s"PHASE6 HARD INVARIANT FAILED: ${i.name} [${i.mode}] violations=${i.violations}"
      )
    )
    hardFailures.isEmpty

  /** Validates one coauthor edge row with core's `CoauthorEdge.validateWithCap`; returns errors. */
  def coauthorContract(r: Row, cap: Int, prov: Provenance): Seq[String] =
    try
      val edge = CoauthorEdge(
        SchemaVersions.CoauthorEdge.current,
        EdgeId
          .parse(r.getString(0))
          .fold(e => throw IllegalArgumentException(e.toString), identity),
        ResearcherPair
          .canonical(
            ResearcherId
              .parse(r.getString(1))
              .fold(e => throw IllegalArgumentException(e.toString), identity),
            ResearcherId
              .parse(r.getString(2))
              .fold(e => throw IllegalArgumentException(e.toString), identity)
          )
          .fold(e => throw IllegalArgumentException(e.toString), identity),
        TimeWindow(r.getInt(3), r.getInt(4)),
        r.getString(5),
        r.getLong(6),
        r.getInt(7),
        r.getInt(8),
        r.getDouble(9),
        r.getSeq[String](10)
          .map(w =>
            WorkId.parse(w).fold(e => throw IllegalArgumentException(e.toString), identity)
          ),
        prov
      )
      CoauthorEdge
        .validateWithCap(edge, cap)
        .fold(es => Seq(s"${r.getString(0)}: ${es.mkString("; ")}"), _ => Nil)
    catch case NonFatal(e) => Seq(s"${r.getString(0)}: ${e.getMessage}")

  /** Validates one researcher row as a core `CanonicalResearcher`; returns errors. */
  def researcherContract(r: Row, prov: Provenance): Seq[String] =
    try
      val rec = CanonicalResearcher(
        SchemaVersions.CanonicalResearcher.current,
        ResearcherId
          .parse(r.getString(0))
          .fold(e => throw IllegalArgumentException(e.toString), identity),
        r.getString(1),
        SourceType
          .fromWire(r.getString(2))
          .fold(e => throw IllegalArgumentException(e.toString), identity),
        r.getString(3),
        Option(r.getString(4)),
        r.getSeq[String](5)
          .map(m =>
            MentionId.parse(m).fold(e => throw IllegalArgumentException(e.toString), identity)
          ),
        r.getSeq[String](6)
          .map(i =>
            InstitutionId.parse(i).fold(e => throw IllegalArgumentException(e.toString), identity)
          ),
        prov
      )
      Wire.validate(rec).fold(es => Seq(s"${r.getString(0)}: ${es.mkString("; ")}"), _ => Nil)
    catch case NonFatal(e) => Seq(s"${r.getString(0)}: ${e.getMessage}")
