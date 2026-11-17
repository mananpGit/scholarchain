package scholarchain.spark.phase6

import org.apache.hadoop.fs.Path as HPath
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.storage.StorageLevel
import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import scala.collection.mutable
import scala.util.chaining.scalaUtilChainingOps
import scala.util.control.NonFatal

/** Phase 6 Round 2 runner: job 3 (collaboration breadth and team size), job 4 (connected
  * components) and job 8 (coreness), per `includeProbabilisticMerges` mode and per Round 1 window.
  *
  * Reads only Round 1 tables, after checking the Round 1 manifest's SHA-256, run ID, status, the
  * table schemas, and the table row counts against that manifest. Writes Parquet under
  * `<output>/tables/<table>/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>/`, a core
  * `Provenance` sidecar per table, and `<output>/run-manifest.json`.
  */
object Round2GraphAnalytics:
  val Stage = "phase06-round2-graph-analytics"

  final case class Invariant(
      name: String,
      scope: String,
      violations: Long,
      hard: Boolean,
      description: String,
      examples: Seq[String]
  ):
    def passed: Boolean = violations == 0

  private def field(n: String, t: DataType) = StructField(n, t, nullable = true)
  private val ModeField = field("includeProbabilisticMerges", BooleanType)
  val AuthoredSchema: StructType =
    StructType(
      Seq(
        field("researcherId", StringType),
        field("workId", StringType),
        field("year", IntegerType),
        ModeField
      )
    )
  val WorkSchema: StructType = StructType(
    Seq(
      field("workId", StringType),
      field("year", IntegerType),
      field("maxSourceTeamSize", IntegerType),
      field("distinctResearcherCount", LongType),
      ModeField
    )
  )
  val ResearcherSchema: StructType = StructType(Seq(field("researcherId", StringType), ModeField))
  val EdgeSchema: StructType = StructType(
    Seq(
      field("lowResearcherId", StringType),
      field("highResearcherId", StringType),
      field("jointPublicationCount", LongType),
      field("weight", DoubleType),
      field("edgeId", StringType),
      ModeField,
      field("windowStart", IntegerType),
      field("windowEnd", IntegerType)
    )
  )
  val SupportingSchema: StructType = StructType(
    Seq(
      field("lowResearcherId", StringType),
      field("highResearcherId", StringType),
      field("workId", StringType),
      field("year", IntegerType),
      field("edgeId", StringType),
      ModeField,
      field("windowStart", IntegerType),
      field("windowEnd", IntegerType)
    )
  )
  private val PartitionCols = Set("includeProbabilisticMerges", "windowStart", "windowEnd")

  /** Tables of a previous Round 2 run that a rerun reads and compares. */
  val PreviousRound2Tables: Seq[String] = Seq(
    "researcher_metrics",
    "researcher_max_team_work",
    "researcher_component",
    "component",
    "researcher_coreness",
    "work_team_size"
  )

  val Measures: Seq[String] = Seq(
    "publicationCount",
    "distinctCoauthorCount",
    "totalCoauthorOccurrences",
    "averageCoauthorsPerPaper",
    "maximumCoauthorsOnOnePaper",
    "weightedDegree",
    "maximumTeamWorkCount",
    "coreness",
    "componentSize"
  )

  def main(args: Array[String]): Unit =
    val cfg =
      Round2Config.parse(args.toSeq).fold(e => { System.err.println(e); sys.exit(2) }, identity)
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

  def run(spark: SparkSession, cfg: Round2Config): Boolean =
    val started = Instant.now()
    val ledger = InputLedger.start()
    val sidecarsWritten = mutable.LinkedHashMap.empty[String, String]
    val stageMetrics = StageMetricsListener()
    val planListener = PlanListener()
    spark.sparkContext.addSparkListener(stageMetrics)
    spark.listenerManager.register(planListener)
    val sc = spark.sparkContext
    val conf = sc.hadoopConfiguration
    val checkpointUri = s"${cfg.outputUri}/checkpoints"
    sc.setCheckpointDir(checkpointUri)
    val tablesUri = s"${cfg.outputUri}/tables"
    def step(name: String): Unit =
      sc.setJobDescription(name)
      println(s"PHASE6R2 ${Instant.now()} step: $name")
    val counts = mutable.LinkedHashMap.empty[String, ujson.Value]
    def put(k: String, v: ujson.Value): Unit =
      counts(k) = v
      println(s"PHASE6R2 count $k = ${ujson.write(v)}")
    val invariants = mutable.ArrayBuffer.empty[Invariant]
    def record(
        name: String,
        scope: String,
        n: Long,
        hard: Boolean,
        description: String,
        ex: Seq[String]
    ): Unit =
      invariants += Invariant(name, scope, n, hard, description, ex)
      println(
        s"PHASE6R2 invariant $name [$scope] violations=$n ${if n == 0 then "PASS" else "FAIL"}"
      )
    def check(
        name: String,
        scope: String,
        df: DataFrame,
        hard: Boolean,
        description: String
    ): Long =
      val n = df.count()
      record(
        name,
        scope,
        n,
        hard,
        description,
        if n == 0 then Nil else df.limit(cfg.exampleLimit).collect().toSeq.map(_.mkString(" | "))
      )
      n
    def readBytes(uri: String): Array[Byte] =
      val p = HPath(URI(uri))
      val in = p.getFileSystem(conf).open(p)
      try in.readAllBytes()
      finally in.close()
    def writeText(uri: String, text: String): Unit =
      val p = HPath(URI(uri))
      val out = p.getFileSystem(conf).create(p, true)
      try out.write(text.getBytes(StandardCharsets.UTF_8))
      finally out.close()
    def listParquet(uri: String): Int =
      val p = HPath(URI(uri))
      val it = p.getFileSystem(conf).listFiles(p, true)
      var n = 0
      while it.hasNext do if it.next().getPath.getName.endsWith(".parquet") then n += 1
      n
    def num(l: Long): ujson.Value = ujson.Num(l.toDouble)

    // ---- Round 1 identity -----------------------------------------------------------------------
    step("round 1 manifest")
    val manifestUri = s"${cfg.round1Uri}/run-manifest.json"
    ledger.read(manifestUri, InputKind.Identity)
    val manifestBytes = readBytes(manifestUri)
    val sha = MessageDigest
      .getInstance("SHA-256")
      .digest(manifestBytes)
      .map(b => f"${b & 0xff}%02x")
      .mkString
    val r1 = ujson.read(String(manifestBytes, StandardCharsets.UTF_8))
    val r1Status = r1("status").str
    val r1RunId = r1("runId").str
    record(
      "round1-manifest-sha256",
      "-",
      if sha == cfg.round1ManifestSha256 then 0 else 1,
      true,
      "Round 1 manifest SHA-256 equals the configured value",
      Seq(sha)
    )
    record(
      "round1-run-id",
      "-",
      if r1RunId == cfg.round1RunId then 0 else 1,
      true,
      "Round 1 manifest run ID equals the configured value",
      Seq(r1RunId)
    )
    record(
      "round1-status",
      "-",
      if r1Status == "COMPLETE" then 0 else 1,
      true,
      "Round 1 manifest status is COMPLETE",
      Seq(r1Status)
    )
    val identityOk = invariants.forall(_.passed)
    val windows =
      r1("windows").arr.map(w => TimeWindow(w("startYear").num.toInt, w("endYear").num.toInt)).toSeq
    val r1Inputs = r1("inputs")
    val r1Tables = s"${cfg.round1Uri}/tables"
    def r1Rows(table: String): Long = r1("counts")(s"table.$table")("rows").str.toLong

    // ---- Round 1 tables: schema and row-count checks ---------------------------------------------
    // Every input read is recorded in the run's input ledger (findings M3, R3, R4, R6).
    def readR1(table: String, schema: StructType): DataFrame =
      val uri = s"$r1Tables/$table"
      ledger.read(uri, InputKind.Parquet)
      val fileSchema = spark.read.parquet(uri).schema
      val missing = schema.fields.filterNot(f => PartitionCols(f.name)).filterNot { f =>
        fileSchema.fields.exists(g => g.name == f.name && g.dataType == f.dataType)
      }
      record(
        s"round1-schema.$table",
        "-",
        missing.length.toLong,
        true,
        s"columns of Round 1 $table missing or of another type",
        missing.map(_.toString).toSeq
      )
      val df = spark.read.schema(schema).parquet(uri)
      val n = df.count()
      ledger.checkedCount(uri, n)
      record(
        s"round1-rows.$table",
        "-",
        math.abs(n - r1Rows(table)),
        true,
        s"|rows of Round 1 $table - Round 1 manifest count|",
        Seq(s"read=$n manifest=${r1Rows(table)}")
      )
      df
    step("round 1 tables")
    val authoredAll = if identityOk then readR1("authored", AuthoredSchema) else null
    val workAll = if identityOk then readR1("work", WorkSchema) else null
    val researcherAll = if identityOk then readR1("researcher", ResearcherSchema) else null
    val edgeAll = if identityOk then readR1("coauthor_edge", EdgeSchema) else null
    val supportingAll =
      if identityOk then readR1("coauthor_supporting_work", SupportingSchema) else null

    // The original Round 2 run this rerun must reproduce (apart from the new flag columns).
    val previous = cfg.previousRound2.map { (uri, runId, expectedSha) =>
      ledger.read(s"$uri/run-manifest.json", InputKind.Identity)
      val bytes = readBytes(s"$uri/run-manifest.json")
      val got =
        MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
      val prevManifest = ujson.read(String(bytes, StandardCharsets.UTF_8))
      val prevRunId = prevManifest("runId").str
      // The previous run's tables are inputs too (compared at the end): count them now, against
      // the previous manifest, so the sidecars can carry them (finding R6).
      PreviousRound2Tables.foreach { t =>
        val tUri = s"$uri/tables/$t"
        ledger.read(tUri, InputKind.Parquet)
        val n = spark.read.parquet(tUri).count()
        ledger.checkedCount(tUri, n)
        val expected = prevManifest("counts")(s"table.$t")("rows") match
          case ujson.Str(s) => s.toLong
          case v => v.num.toLong
        record(
          s"previous-round2-rows.$t",
          "-",
          math.abs(n - expected),
          true,
          s"|rows of the previous Round 2 $t - its manifest count|",
          Seq(s"read=$n manifest=$expected")
        )
      }
      record(
        "previous-round2-manifest-sha256",
        "-",
        if got == expectedSha then 0 else 1,
        true,
        "original Round 2 manifest SHA-256 equals the configured value",
        Seq(got)
      )
      record(
        "previous-round2-run-id",
        "-",
        if prevRunId == runId then 0 else 1,
        true,
        "original Round 2 manifest run ID equals the configured value",
        Seq(prevRunId)
      )
      (uri, prevRunId, got)
    }
    val inputsOk = invariants.forall(_.passed)

    // Every input the run reads (finding R6): the Round 1 manifest and five tables, and, for a
    // rerun, the previous Round 2 manifest and its six tables. The input ledger checks at the end
    // that nothing read is missing from this list.
    val runInputUris = Seq(
      manifestUri,
      s"$r1Tables/authored",
      s"$r1Tables/work",
      s"$r1Tables/researcher",
      s"$r1Tables/coauthor_edge",
      s"$r1Tables/coauthor_supporting_work"
    ) ++ cfg.previousRound2.toSeq.flatMap((uri, _, _) =>
      s"$uri/run-manifest.json" +: PreviousRound2Tables.map(t => s"$uri/tables/$t")
    )
    // Run-level rule (finding R3); the end-of-run audit compares it with a recount (R4).
    val inputRecordCount =
      ProvenanceCounts.inputRecordCount(runInputUris, ledger.checkedCounts).getOrElse(0L)
    val runProvenance = Provenance
      .create(
        r1Inputs("datasetId").str,
        Some(r1Inputs("manifestVersion").str),
        Some(r1Inputs("manifestChecksum").str),
        cfg.configHash,
        Stage,
        cfg.gitCommit,
        runInputUris,
        Seq(tablesUri),
        inputRecordCount,
        0L,
        0L,
        Nil,
        Nil
      )
      .fold(e => throw IllegalStateException(s"run provenance: $e"), identity)

    def writeTable(name: String, df: DataFrame): Long =
      step(s"write $name")
      val uri = s"$tablesUri/$name"
      val back = TableIO.writeAndReadBack(
        spark,
        df,
        uri,
        Seq("includeProbabilisticMerges", "windowStart", "windowEnd")
      )
      val n = back.count()
      val hash = back
        .select(
          sum(xxhash64(back.columns.toSeq.filterNot(PartitionCols).map(col)*).cast("decimal(38,0)"))
        )
        .head()
        .get(0)
      put(
        s"table.$name",
        ujson.Obj(
          "rows" -> num(n),
          "parquetFiles" -> num(listParquet(uri).toLong),
          "contentHashSum" -> String.valueOf(hash),
          "uri" -> uri
        )
      )
      val prov = Provenance
        .create(
          runProvenance.datasetId,
          runProvenance.manifestVersion,
          runProvenance.manifestChecksum,
          cfg.configHash,
          s"$Stage/$name",
          cfg.gitCommit,
          runProvenance.inputUris,
          Seq(uri),
          inputRecordCount,
          n,
          0L,
          Nil,
          Nil
        )
        .fold(e => throw IllegalStateException(s"$name provenance: $e"), identity)
      writeText(s"$uri/_provenance.json", Wire.encode(prov))
      sidecarsWritten(name) = s"$uri/_provenance.json"
      n

    val summaries =
      mutable.LinkedHashMap.empty[(String, TimeWindow), Map[String, Seq[Option[Double]]]]
    val iterationLog = mutable.ArrayBuffer.empty[ujson.Value]

    if inputsOk then
      for includeProb <- cfg.includeProbabilisticMerges do
        val mode = includeProb.toString
        step(s"[$mode] select mode")
        val authored = authoredAll
          .where(col("includeProbabilisticMerges") === includeProb)
          .drop("includeProbabilisticMerges")
          .persist(StorageLevel.MEMORY_AND_DISK)
        val works = workAll
          .where(col("includeProbabilisticMerges") === includeProb)
          .drop("includeProbabilisticMerges")
          .persist(StorageLevel.MEMORY_AND_DISK)
        val edges = edgeAll
          .where(col("includeProbabilisticMerges") === includeProb)
          .drop("includeProbabilisticMerges")
          .persist(StorageLevel.MEMORY_AND_DISK)
        val researcherCount =
          researcherAll.where(col("includeProbabilisticMerges") === includeProb).count()
        put(s"[$mode] input.researchers", num(researcherCount))
        check(
          "authored-work-has-team-size",
          mode,
          authored.join(
            works.where(col("maxSourceTeamSize").isNotNull).select("workId"),
            Seq("workId"),
            "left_anti"
          ),
          hard = true,
          "AUTHORED rows whose work has no maxSourceTeamSize"
        )
        put(
          s"[$mode] work.teamSizeDiffers",
          num(works.where(col("maxSourceTeamSize") =!= col("distinctResearcherCount")).count())
        )
        put(
          s"[$mode] authored.undatedExcludedFromWindows",
          num(authored.where(col("year").isNull).count())
        )

        val perWindow = mutable.ArrayBuffer
          .empty[(DataFrame, DataFrame, DataFrame, DataFrame, DataFrame, DataFrame)]
        for w <- windows do
          val scope = s"$mode/${w.startYear}-${w.endYear}"
          val withWindow = (df: DataFrame) =>
            df.withColumn("includeProbabilisticMerges", lit(includeProb))
              .withColumn("windowStart", lit(w.startYear))
              .withColumn("windowEnd", lit(w.endYear))
          step(s"[$scope] job 3 collaboration statistics")
          val rw = CollaborationStats
            .researcherWorks(authored, works, w)
            .persist(StorageLevel.MEMORY_AND_DISK)
          val ew = edges
            .where(col("windowStart") === w.startYear && col("windowEnd") === w.endYear)
            .select("lowResearcherId", "highResearcherId", "weight")
            .persist(StorageLevel.MEMORY_AND_DISK)
          val stats = CollaborationStats.metrics(rw, ew, cfg.maximumTeamWorkCap)
          val metrics3 = stats.metrics.persist(StorageLevel.MEMORY_AND_DISK)
          val nodeCount = metrics3.count()
          val edgeCount = ew.count()
          put(s"[$scope] graph", ujson.Obj("nodes" -> num(nodeCount), "edges" -> num(edgeCount)))
          val nodes = metrics3.select(col("researcherId").as("id"))
          check(
            "edge-endpoint-has-publication",
            scope,
            ew.select(col("lowResearcherId").as("id"))
              .unionByName(ew.select(col("highResearcherId").as("id")))
              .distinct()
              .join(nodes, Seq("id"), "left_anti"),
            hard = true,
            "coauthor-edge endpoints without a work in the window"
          )
          val graphEdges =
            ew.select(col("lowResearcherId").as("src"), col("highResearcherId").as("dst"))

          step(s"[$scope] job 4 connected components")
          val cc = ConnectedComponents.run(
            nodes,
            graphEdges,
            cfg.maxIterations,
            cfg.checkpointEvery,
            (i, c) => println(s"PHASE6R2 [$scope] components iteration $i changed=$c")
          )
          val comp = cc.components.persist(StorageLevel.MEMORY_AND_DISK)
          record(
            "components-converged",
            scope,
            if cc.converged then 0 else 1,
            true,
            s"components converged within ${cfg.maxIterations} iterations",
            Seq(s"iterations=${cc.iterations}")
          )
          check(
            "component-covers-nodes-once",
            scope,
            comp
              .groupBy("id")
              .count()
              .where(col("count") =!= 1)
              .unionByName(
                nodes.join(comp.select("id"), Seq("id"), "left_anti").withColumn("count", lit(0L))
              ),
            hard = true,
            "nodes without exactly one component"
          )
          val labelled = graphEdges
            .join(comp.select(col("id").as("src"), col("componentId").as("c1")), "src")
            .join(comp.select(col("id").as("dst"), col("componentId").as("c2")), "dst")
          check(
            "edge-within-one-component",
            scope,
            labelled.where(col("c1") =!= col("c2")),
            hard = true,
            "edges whose ends have different component IDs"
          )
          check(
            "component-id-is-smallest-member",
            scope,
            comp
              .groupBy("componentId")
              .agg(min("id").as("m"))
              .where(col("m") =!= col("componentId")),
            hard = true,
            "components whose ID is not their smallest member"
          )
          val componentTable = comp
            .groupBy("componentId")
            .agg(count(lit(1)).as("componentSize"))
            .join(
              labelled.groupBy(col("c1").as("componentId")).agg(count(lit(1)).as("edgeCount")),
              Seq("componentId"),
              "left"
            )
            .withColumn("edgeCount", coalesce(col("edgeCount"), lit(0L)))
            .persist(StorageLevel.MEMORY_AND_DISK)
          val largest = componentTable.agg(max("componentSize")).head().getLong(0)
          val compSummary = ujson.Obj(
            "components" -> num(componentTable.count()),
            "largestComponentSize" -> num(largest),
            "largestComponentFraction" -> ujson.Num(if nodeCount == 0 then 0.0
            else largest.toDouble / nodeCount),
            "singletonResearchers" -> num(componentTable.where(col("componentSize") === 1).count()),
            "iterations" -> num(cc.iterations.toLong),
            "converged" -> ujson.Bool(cc.converged),
            "changesPerIteration" -> ujson.Arr.from(cc.changes.map(num))
          )
          put(s"[$scope] components", compSummary)

          step(s"[$scope] job 8 coreness")
          val kc = KCore.run(
            nodes,
            graphEdges,
            cfg.maxIterations,
            cfg.checkpointEvery,
            (i, c) => println(s"PHASE6R2 [$scope] coreness iteration $i changed=$c")
          )
          val cores = kc.coreness.persist(StorageLevel.MEMORY_AND_DISK)
          record(
            "coreness-converged",
            scope,
            if kc.converged then 0 else 1,
            true,
            s"coreness converged within ${cfg.maxIterations} iterations",
            Seq(s"iterations=${kc.iterations}")
          )
          check(
            "coreness-k-core-property",
            scope,
            KCore.violations(cores, graphEdges),
            hard = true,
            "nodes with coreness above degree or with fewer than coreness neighbours of coreness >= it"
          )
          val coreDist = cores.groupBy("coreness").count().orderBy("coreness").collect()
          put(
            s"[$scope] coreness",
            ujson.Obj(
              "maxCore" -> num(coreDist.lastOption.map(_.getInt(0).toLong).getOrElse(0L)),
              "iterations" -> num(kc.iterations.toLong),
              "converged" -> ujson.Bool(kc.converged),
              "changesPerIteration" -> ujson.Arr.from(kc.changes.map(num)),
              "distribution" -> ujson.Obj.from(
                coreDist.map(r => r.getInt(0).toString -> num(r.getLong(1)))
              )
            )
          )

          step(s"[$scope] assemble metrics")
          val metrics = metrics3
            .join(
              comp.select(col("id").as("researcherId"), col("componentId"), col("componentSize")),
              Seq("researcherId")
            )
            .join(
              cores.select(col("id").as("researcherId"), col("degree"), col("coreness")),
              Seq("researcherId")
            )
            .withColumn(
              "maximumTeamWorksUri",
              when(
                col("maximumTeamWorkCount") > 0,
                concat(
                  lit(
                    s"$tablesUri/researcher_max_team_work/includeProbabilisticMerges=$mode/windowStart=${w.startYear}/windowEnd=${w.endYear}#researcherId="
                  ),
                  col("researcherId")
                )
              )
            )
            .persist(StorageLevel.MEMORY_AND_DISK)
          check(
            "degree-equals-distinct-coauthors",
            scope,
            metrics.where(col("degree") =!= col("distinctCoauthorCount")),
            hard = true,
            "graph degree differs from distinctCoauthorCount"
          )
          check(
            "maximum-team-list-shape",
            scope,
            metrics.where(
              (col("maximumCoauthorsOnOnePaper") > 0) =!= (col("maximumTeamWorkCount") > 0) ||
                size(col("maximumTeamWorkIds")) =!= least(
                  col("maximumTeamWorkCount"),
                  lit(cfg.maximumTeamWorkCap.toLong)
                )
            ),
            hard = true,
            "maximum-team list empty iff M = 0 and holding min(cap, count) IDs"
          )
          // Human decision on Round 2, option (c): keep every row, flag the ones core rejects.
          val flaggedMetrics = CollaborationStats
            .flagCoreContract(metrics, w, cfg.maximumTeamWorkCap, runProvenance)
            .persist(StorageLevel.MEMORY_AND_DISK)
          check(
            "flagged-rows-kept",
            scope,
            flaggedMetrics.groupBy().count().where(col("count") =!= nodeCount),
            hard = true,
            "flagging changed the number of metrics rows"
          )
          val byRule = flaggedMetrics
            .select(explode(col("brokenRules")).as("rule"))
            .groupBy("rule")
            .count()
            .collect()
            .map(r => r.getString(0) -> r.getLong(1))
            .sortBy(_._1)
          val flaggedCount = flaggedMetrics.where(col("coreContractViolation")).count()
          record(
            "core-researcher-metrics-contract",
            scope,
            flaggedCount,
            false,
            "researcher-window rows that core ResearcherMetrics.validateWithCap rejects; kept and flagged (coreContractViolation, brokenRules)",
            byRule.toSeq.map((k, v) => s"$k: $v")
          )
          put(s"[$scope] coreContract.flaggedRows", num(flaggedCount))
          put(
            s"[$scope] coreContract.errorsByRule",
            ujson.Obj.from(byRule.map((k, v) => k -> num(v)))
          )

          // Step 0 (b): five examples per broken rule, with the works that explain them.
          val supportingW = supportingAll
            .where(
              col("includeProbabilisticMerges") === includeProb &&
                col("windowStart") === w.startYear && col("windowEnd") === w.endYear
            )
            .select("lowResearcherId", "highResearcherId", "workId")
          val examples = byRule.map { (rule, _) =>
            val ids = flaggedMetrics
              .where(array_contains(col("brokenRules"), rule))
              .select("researcherId")
              .orderBy("researcherId")
              .limit(5)
              .collect()
              .map(_.getString(0))
              .toSeq
            val heads = flaggedMetrics
              .where(col("researcherId").isin(ids*))
              .select(
                "researcherId",
                "publicationCount",
                "distinctCoauthorCount",
                "totalCoauthorOccurrences",
                "maximumCoauthorsOnOnePaper"
              )
              .collect()
              .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2), r.getLong(3), r.getInt(4)))
              .toMap
            val edgeCoauthors = supportingW
              .select(
                col("lowResearcherId").as("researcherId"),
                col("highResearcherId").as("other"),
                col("workId")
              )
              .unionByName(
                supportingW.select(
                  col("highResearcherId").as("researcherId"),
                  col("lowResearcherId").as("other"),
                  col("workId")
                )
              )
              .where(col("researcherId").isin(ids*))
              .groupBy("researcherId", "workId")
              .agg(countDistinct("other").as("edgeCoauthorsOnWork"))
            val details = rw
              .where(col("researcherId").isin(ids*))
              .join(edgeCoauthors, Seq("researcherId", "workId"), "left")
              .withColumn("edgeCoauthorsOnWork", coalesce(col("edgeCoauthorsOnWork"), lit(0L)))
              .where(
                col("edgeCoauthorsOnWork") =!= col("coauthorsOnPaper") || col("teamSizeDiffers")
              )
              .orderBy("researcherId", "workId")
              .collect()
              .map(r =>
                (
                  r.getAs[String]("researcherId"),
                  r.getAs[String]("workId"),
                  r.getAs[Int]("maxSourceTeamSize"),
                  r.getAs[Long]("distinctResearcherCount"),
                  r.getAs[Long]("edgeCoauthorsOnWork")
                )
              )
              .groupBy(_._1)
            rule -> ujson.Arr.from(ids.map { id =>
              val (p, c, t, m) = heads(id)
              val ws = details.get(id).fold(Seq.empty[(String, String, Int, Long, Long)])(_.toSeq)
              ujson.Obj(
                "researcherId" -> id,
                "window" -> s"${w.startYear}-${w.endYear}",
                "P" -> num(p),
                "C" -> num(c),
                "T" -> num(t),
                "M" -> num(m.toLong),
                "works" -> ujson.Arr.from(
                  ws.take(20)
                    .map((_, wid, s, d, e) =>
                      ujson.Obj(
                        "workId" -> wid,
                        "maxSourceTeamSize" -> num(s.toLong),
                        "coauthorsOnPaper" -> num(math.max(s - 1, 0).toLong),
                        "distinctResearcherCount" -> num(d),
                        "edgeCoauthorsOnWork" -> num(e)
                      )
                    )
                ),
                "cause" -> Round2GraphAnalytics.cause(
                  rule,
                  p,
                  c,
                  t,
                  m,
                  ws.map((_, wid, s, d, e) => (wid, s, d, e))
                )
              )
            })
          }
          put(s"[$scope] coreContract.examples", ujson.Obj.from(examples.toSeq))

          // Step 0 (c): distributions with all rows and excluding flagged rows.
          val core6 = Seq(
            "publicationCount",
            "distinctCoauthorCount",
            "totalCoauthorOccurrences",
            "averageCoauthorsPerPaper",
            "maximumCoauthorsOnOnePaper",
            "weightedDegree"
          )
          def dist(df: DataFrame): ujson.Value =
            val a = core6.flatMap(m =>
              Seq(
                min(col(m)).cast("double"),
                expr(s"percentile($m, 0.5)"),
                expr(s"percentile($m, 0.95)"),
                max(col(m)).cast("double")
              )
            )
            val r = df.agg(a.head, a.tail*).head()
            ujson.Obj.from(core6.zipWithIndex.map { (m, i) =>
              m -> ujson.Arr.from(
                (0 until 4).map(j =>
                  Option(r.get(i * 4 + j)).fold(ujson.Null: ujson.Value)(v =>
                    ujson.Num(v.asInstanceOf[Number].doubleValue)
                  )
                )
              )
            })
          put(
            s"[$scope] stats.minMedianP95Max",
            ujson.Obj(
              "allRows" -> dist(flaggedMetrics),
              "excludesFlaggedRows" -> dist(flaggedMetrics.where(!col("coreContractViolation")))
            )
          )
          put(
            s"[$scope] maximumTeamWorkCount.aboveCap",
            num(metrics.where(col("maximumTeamWorkCount") > cfg.maximumTeamWorkCap).count())
          )
          put(
            s"[$scope] teamSizeDisagreement.researchers",
            num(metrics.where(col("teamSizeDisagreementWorkCount") > 0).count())
          )
          put(
            s"[$scope] edgeVsTeam",
            ujson.Obj(
              "mAboveC" -> num(
                metrics
                  .where(col("maximumCoauthorsOnOnePaper") > col("distinctCoauthorCount"))
                  .count()
              ),
              "cAboveT" -> num(
                metrics
                  .where(col("distinctCoauthorCount") > col("totalCoauthorOccurrences"))
                  .count()
              )
            )
          )

          val aggs = Measures.flatMap(m =>
            Seq(
              min(col(m)).cast("double"),
              expr(s"percentile($m, 0.5)"),
              expr(s"percentile($m, 0.95)"),
              max(col(m)).cast("double")
            )
          )
          val srow = metrics.agg(aggs.head, aggs.tail*).head()
          val summary = Measures.zipWithIndex.map { (m, i) =>
            m -> (0 until 4)
              .map(j => Option(srow.get(i * 4 + j)).map(_.asInstanceOf[Number].doubleValue))
              .toSeq
          }.toMap
          summaries((mode, w)) = summary
          put(
            s"[$scope] summary",
            ujson.Obj.from(
              Measures.map(m =>
                m -> ujson.Arr.from(summary(m).map(_.fold(ujson.Null: ujson.Value)(ujson.Num(_))))
              )
            )
          )
          iterationLog += ujson.Obj(
            "mode" -> mode,
            "window" -> s"${w.startYear}-${w.endYear}",
            "componentsIterations" -> num(cc.iterations.toLong),
            "corenessIterations" -> num(kc.iterations.toLong)
          )

          perWindow += ((
            withWindow(flaggedMetrics.drop("degree")),
            withWindow(stats.maxTeamWorks),
            withWindow(
              comp.select(col("id").as("researcherId"), col("componentId"), col("componentSize"))
            ),
            withWindow(componentTable),
            withWindow(cores.select(col("id").as("researcherId"), col("degree"), col("coreness"))),
            withWindow(
              works
                .where(CoauthorGraph.inWindow(col("year"), w))
                .select("workId", "year", "maxSourceTeamSize", "distinctResearcherCount")
                .withColumn(
                  "teamSizeDiffers",
                  col("maxSourceTeamSize") =!= col("distinctResearcherCount")
                )
                .withColumn("coauthorsOnPaper", greatest(col("maxSourceTeamSize") - 1, lit(0)))
            )
          ))

        step(s"[$mode] write tables")
        def all(
            f: ((DataFrame, DataFrame, DataFrame, DataFrame, DataFrame, DataFrame)) => DataFrame
        ) = perWindow.map(f).reduce(_ unionByName _)
        writeTable("researcher_metrics", all(_._1))
        writeTable("researcher_max_team_work", all(_._2))
        writeTable("researcher_component", all(_._3))
        writeTable("component", all(_._4))
        writeTable("researcher_coreness", all(_._5))
        writeTable("work_team_size", all(_._6))

    // ---- Equality with the original Round 2 tables (apart from the new columns) ----------------
    if inputsOk then
      previous.foreach { (prevUri, _, _) =>
        val partitionFields =
          Seq(ModeField, field("windowStart", IntegerType), field("windowEnd", IntegerType))
        def dataFields(uri: String) =
          spark.read.parquet(uri).schema.fields.filterNot(f => PartitionCols(f.name)).toSeq
        // maximumTeamWorksUri embeds the output location; compare it from `tables/` on.
        def normalised(df: DataFrame): DataFrame =
          if df.columns.contains("maximumTeamWorksUri") then
            df.withColumn(
              "maximumTeamWorksUri",
              regexp_replace(col("maximumTeamWorksUri"), "^.*/tables/", "tables/")
            )
          else df
        PreviousRound2Tables
          .foreach { name =>
            step(s"compare $name with original Round 2")
            val oldUri = s"$prevUri/tables/$name"
            val newUri = s"$tablesUri/$name"
            val original = dataFields(oldUri)
            val added = dataFields(newUri).map(_.name).filterNot(n => original.exists(_.name == n))
            val cols = (original ++ partitionFields).map(f => col(f.name))
            val schemaOld = StructType(original ++ partitionFields)
            val schemaNew = StructType(dataFields(newUri) ++ partitionFields)
            def fingerprint(df: DataFrame): (Long, String) =
              val r = normalised(df.select(cols*))
                .agg(count(lit(1)), sum(xxhash64(cols*).cast("decimal(38,0)")))
                .head()
              (r.getLong(0), String.valueOf(r.get(1)))
            val (oldRows, oldHash) = fingerprint(spark.read.schema(schemaOld).parquet(oldUri))
            val (newRows, newHash) = fingerprint(spark.read.schema(schemaNew).parquet(newUri))
            put(
              s"compareWithOriginalRound2.$name",
              ujson.Obj(
                "originalRows" -> num(oldRows),
                "rerunRows" -> num(newRows),
                "originalContentHash" -> oldHash,
                "rerunContentHashOverOriginalColumns" -> newHash,
                "addedColumns" -> ujson.Arr.from(added.map(ujson.Str(_)))
              )
            )
            record(
              s"rerun-equals-original-round2.$name",
              "-",
              if oldRows == newRows && oldHash == newHash then 0 else 1,
              true,
              s"$name: same rows and same content hash over the original columns (maximumTeamWorksUri compared from tables/)",
              Seq(s"rows $oldRows vs $newRows; hash $oldHash vs $newHash")
            )
          }
      }

    // ---- false vs true delta ----------------------------------------------------------------------
    val delta = ujson.Arr.from(
      for
        w <- windows
        f <- summaries.get(("false", w)).toSeq
        t <- summaries.get(("true", w)).toSeq
        m <- Measures
      yield ujson.Obj(
        "window" -> s"${w.startYear}-${w.endYear}",
        "measure" -> m,
        "stats" -> "min,median,p95,max",
        "false" -> ujson.Arr.from(f(m).map(_.fold(ujson.Null: ujson.Value)(ujson.Num(_)))),
        "true" -> ujson.Arr.from(t(m).map(_.fold(ujson.Null: ujson.Value)(ujson.Num(_)))),
        "trueMinusFalse" -> ujson.Arr.from(
          f(m)
            .zip(t(m))
            .map((a, b) =>
              (for x <- a; y <- b yield y - x).fold(ujson.Null: ujson.Value)(ujson.Num(_))
            )
        )
      )
    )

    step("provenance audit")
    val (audits, recountTotal) = ProvenanceCounts.audit(
      spark,
      ledger,
      runInputUris,
      sidecarsWritten.toSeq,
      u => String(readBytes(u), StandardCharsets.UTF_8)
    )
    audits.foreach(a =>
      record(a.name, "-", a.violations, true, a.description, a.examples.take(cfg.exampleLimit))
    )
    put("provenance.inputRecordCountRecount", num(recountTotal))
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
    val manifest = ujson.Obj(
      "stage" -> Stage,
      "status" -> (if hardFailures.isEmpty then "COMPLETE" else "FAILED"),
      "startedAt" -> started.toString,
      "finishedAt" -> Instant.now().toString,
      "runId" -> runProvenance.runId.value,
      "configHash" -> cfg.configHash,
      "params" -> ujson.Obj.from(cfg.params.toSeq.sortBy(_._1).map((k, v) => k -> ujson.Str(v))),
      "gitCommit" -> cfg.gitCommit,
      "gitDirty" -> cfg.gitDirty,
      "originalRound2" -> previous.fold(ujson.Null: ujson.Value)((u, id, s) =>
        ujson.Obj("uri" -> u, "runId" -> id, "manifestSha256" -> s)
      ),
      "round1" -> ujson.Obj(
        "uri" -> cfg.round1Uri,
        "manifestUri" -> manifestUri,
        "runId" -> r1RunId,
        "manifestSha256" -> sha,
        "status" -> r1Status
      ),
      "versions" -> ujson
        .Obj(
          "spark" -> spark.version,
          "scalaLibrary" -> scala.util.Properties.versionNumberString,
          "java" -> sys.props("java.version"),
          "master" -> sc.master,
          "shufflePartitions" -> spark.conf.get("spark.sql.shuffle.partitions"),
          "driverMaxHeapMiB" -> num(Runtime.getRuntime.maxMemory / 1048576)
        )
        .tap(o => RunVersions.fields(spark).foreach((k, v) => o(k) = v)),
      "provenanceRule" -> ProvenanceCounts.Rule,
      "pathScheme" -> Option(URI(cfg.outputUri).getScheme).getOrElse("none"),
      "checkpoint" -> ujson.Obj(
        "dir" -> checkpointUri,
        "reliableEvery" -> num(cfg.checkpointEvery.toLong),
        "localEveryIteration" -> true,
        "maxIterations" -> num(cfg.maxIterations.toLong)
      ),
      "windows" -> ujson.Arr.from(
        windows.map(w =>
          ujson.Obj("startYear" -> num(w.startYear.toLong), "endYear" -> num(w.endYear.toLong))
        )
      ),
      "iterations" -> ujson.Arr.from(iterationLog),
      "counts" -> ujson.Obj.from(counts.toSeq),
      "deltaTrueMinusFalse" -> delta,
      "invariants" -> ujson.Arr.from(
        invariants
          .filterNot(i => ConstructionGuards.isGuard(i.name, i.scope))
          .map(i =>
            ujson.Obj(
              "name" -> i.name,
              "scope" -> i.scope,
              "violations" -> num(i.violations),
              "hard" -> i.hard,
              "result" -> (if i.passed then "PASS" else "FAIL"),
              "description" -> i.description,
              "examples" -> ujson.Arr.from(i.examples.map(ujson.Str(_)))
            )
          )
      ),
      "constructionGuards" -> ujson.Arr.from(
        invariants
          .filter(i => ConstructionGuards.isGuard(i.name, i.scope))
          .map(i =>
            ujson.Obj(
              "name" -> i.name,
              "scope" -> i.scope,
              "kind" -> "construction-guard",
              "violations" -> num(i.violations),
              "result" -> (if i.passed then "PASS" else "FAIL"),
              "whyItCannotFail" -> ConstructionGuards.reason(i.name)
            )
          )
      ),
      "joinAndExchangeOperators" -> ujson.Obj.from(
        planListener.operatorCounts.map((k, v) => k -> num(v.toLong))
      ),
      "longestStageMs" -> num(stages.map(_.durationMs).maxOption.getOrElse(0L)),
      "totalShuffleReadBytes" -> num(stages.map(_.shuffleReadBytes).sum),
      "totalShuffleWriteBytes" -> num(stages.map(_.shuffleWriteBytes).sum)
    )
    writeText(s"${cfg.outputUri}/run-manifest.json", ujson.write(manifest, indent = 2) + "\n")
    println(
      s"PHASE6R2 manifest written: ${cfg.outputUri}/run-manifest.json status=${manifest("status").str}"
    )
    hardFailures.foreach(i =>
      System.err.println(
        s"PHASE6R2 HARD INVARIANT FAILED: ${i.name} [${i.scope}] violations=${i.violations}"
      )
    )
    hardFailures.isEmpty

  /** Plain-language cause of a flagged row, from the researcher's works in the window: (work ID,
    * maxSourceTeamSize s, distinctResearcherCount d, edge coauthors of the researcher on it e).
    */
  def cause(
      rule: String,
      p: Long,
      c: Long,
      t: Long,
      m: Int,
      works: Seq[(String, Int, Long, Long)]
  ): String =
    def show(ws: Seq[(String, Int, Long, Long)]) =
      ws.take(5)
        .map((w, s, d, e) =>
          s"$w (maxSourceTeamSize $s, distinct researchers $d, edge coauthors $e)"
        )
        .mkString("; ")
    if rule.startsWith("distinctCoauthorCount") then
      val over = works.filter((_, s, _, e) => e > math.max(s - 1, 0))
      s"C = $c edge coauthors exceed T = $t team-size coauthors. On ${over.size} work(s) the researcher has more edge coauthors than maxSourceTeamSize - 1: ${show(over)}. " +
        "On these works the source records together name more distinct researchers than the largest single record " +
        "(d > s): the same people on different source records were not merged into one researcher, so each record's coauthors " +
        "became separate COAUTHORED_WITH edges, while T counts only the largest record's team."
    else if rule.startsWith("maximumCoauthorsOnOnePaper") then
      val top = works.filter((_, s, _, e) => math.max(s - 1, 0) == m && e < m)
      s"M = $m comes from the largest source team, but the researcher has only C = $c distinct edge coauthors. " +
        s"Works with maxSourceTeamSize - 1 = $m and fewer edge coauthors: ${show(top)}. " +
        "The largest source record lists more authors than resolve to distinct coauthor researchers of this researcher on that work " +
        "(when d < s several of its mentions resolved to one researcher; when d >= s the largest record is not the one whose pairs reached this researcher), " +
        "so M counts slots that are not separate coauthor edges."
    else s"core rule '$rule' broken (P = $p, C = $c, T = $t, M = $m)"
