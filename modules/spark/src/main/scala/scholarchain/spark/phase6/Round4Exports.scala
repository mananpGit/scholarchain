package scholarchain.spark.phase6

import org.apache.hadoop.fs.Path as HPath
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.apache.spark.storage.StorageLevel
import scholarchain.core.model.Provenance
import scholarchain.core.wire.Wire

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.chaining.scalaUtilChainingOps

/** Phase 6 Round 4 runner: job 9 (window comparison), job 10 (summaries), job 11 (export).
  *
  * Inputs are the Round 1, flagged Round 2 and Round 3 tables only (plus the source records they
  * carry). Edges are `coauthor_edge` rows only; `possible_same` is read only to prove that no
  * exported edge is a possible-same link, and it is never exported.
  */
object Round4Exports:
  val Stage = "phase06-round4-windows-summaries-export"

  final case class Invariant(
      name: String,
      scope: String,
      violations: Long,
      hard: Boolean,
      description: String,
      examples: Seq[String]
  ):
    def passed: Boolean = violations == 0

  private val ModeCol = "includeProbabilisticMerges"
  private val Parts = ExportLayout.PartitionColumns
  private def ddl(s: String): StructType = StructType.fromDDL(s)
  private val M = s"$ModeCol BOOLEAN"
  private val P = s"$M, windowStart INT, windowEnd INT"

  /** Explicit read schemas (checked against the Parquet footers before use). */
  val Round1Schemas: Seq[(String, StructType)] = Seq(
    "researcher" -> ddl(
      s"researcherId STRING, componentCount BIGINT, refinedKey STRING, phase5ClusterCount BIGINT, phase5ClusterId STRING, anchorKind STRING, anchorSource STRING, anchorKey STRING, displayName STRING, mentionCount BIGINT, mentionIds ARRAY<STRING>, componentsSharingAnchor BIGINT, invalidAnchorCount BIGINT, orcid STRING, workCount BIGINT, datedWorkCount BIGINT, institutionIds ARRAY<STRING>, $M"
    ),
    "work" -> ddl(
      s"workId STRING, phase5WorkClusterId STRING, memberWorkIds ARRAY<STRING>, sourceRecords ARRAY<STRUCT<workId: STRING, source: STRING, sourceWorkKey: STRING>>, sourceRecordCount BIGINT, title STRING, dois ARRAY<STRING>, years ARRAY<INT>, venueIds ARRAY<STRING>, topicIds ARRAY<STRING>, sources ARRAY<STRING>, year INT, yearConflict BOOLEAN, maxSourceTeamSize INT, mentionCount BIGINT, teamRecordCount BIGINT, distinctResearcherCount BIGINT, researchersExceedLargestSourceTeam BOOLEAN, $M"
    ),
    "authored" -> ddl(
      s"researcherId STRING, workId STRING, year INT, mentionIds ARRAY<STRING>, mentionCount BIGINT, slots ARRAY<STRUCT<source: STRING, sourceWorkKey: STRING, position: INT, mentionId: STRING>>, sourceRecordCount BIGINT, minPosition INT, multipleSlotsOnOneSourceRecord BOOLEAN, edgeId STRING, $M"
    ),
    "coauthor_edge" -> ddl(
      s"lowResearcherId STRING, highResearcherId STRING, jointPublicationCount BIGINT, firstCollaborationYear INT, lastCollaborationYear INT, representativeWorkIds ARRAY<STRING>, policyVersion STRING, weight DOUBLE, edgeId STRING, supportingWorksUri STRING, $P"
    ),
    "coauthor_supporting_work" -> ddl(
      s"lowResearcherId STRING, highResearcherId STRING, workId STRING, year INT, edgeId STRING, $P"
    ),
    "possible_same" -> ddl(
      s"lowMentionId STRING, highMentionId STRING, matchPath STRING, reason STRING, decisionIds ARRAY<STRING>, lowResearcherId STRING, highResearcherId STRING, sameResearcher BOOLEAN, lowPhase5ClusterId STRING, highPhase5ClusterId STRING, $M"
    ),
    "topic" -> ddl(
      "topicId STRING, source STRING, sourceTopicKey STRING, name STRING, parentTopicId STRING, inputRunId STRING"
    ),
    "institution" -> ddl(
      "institutionId STRING, source STRING, sourceInstitutionKey STRING, name STRING, rorId STRING, countryCode STRING, inputRunId STRING"
    ),
    "venue" -> ddl(
      "venueId STRING, source STRING, sourceVenueKey STRING, name STRING, acronym STRING, inputRunId STRING"
    ),
    "has_topic" -> ddl("workId STRING, topicId STRING, edgeId STRING"),
    "published_in" -> ddl("workId STRING, venueId STRING, edgeId STRING"),
    "affiliated_with" -> ddl(
      s"researcherId STRING, institutionId STRING, mentionIds ARRAY<STRING>, edgeId STRING, $M"
    ),
    "resolves_to" -> ddl(
      s"mentionId STRING, workId STRING, source STRING, sourceWorkKey STRING, position INT, rawName STRING, orcid STRING, sourceAuthorKey STRING, researcherId STRING, phase5ClusterId STRING, refinedKey STRING, componentSize INT, edgeId STRING, resolution STRING, $M"
    ),
    "work_member" -> ddl("workId STRING, phase5WorkClusterId STRING, canonicalWorkId STRING")
  )
  val Round2Schemas: Seq[(String, StructType)] = Seq(
    "researcher_metrics" -> ddl(
      s"researcherId STRING, publicationCount BIGINT, distinctCoauthorCount BIGINT, totalCoauthorOccurrences BIGINT, averageCoauthorsPerPaper DOUBLE, maximumCoauthorsOnOnePaper INT, maximumTeamWorkCount BIGINT, maximumTeamWorkIds ARRAY<STRING>, weightedDegree DOUBLE, teamSizeDisagreementWorkCount BIGINT, componentId STRING, componentSize BIGINT, coreness INT, maximumTeamWorksUri STRING, coreContractViolation BOOLEAN, brokenRules ARRAY<STRING>, $P"
    ),
    "researcher_max_team_work" -> ddl(
      s"researcherId STRING, workId STRING, year INT, coauthorsOnPaper INT, $P"
    ),
    "component" -> ddl(s"componentId STRING, componentSize BIGINT, edgeCount BIGINT, $P"),
    "researcher_component" -> ddl(
      s"researcherId STRING, componentId STRING, componentSize BIGINT, $P"
    )
  )
  val Round3Schemas: Seq[(String, StructType)] = Seq(
    "community" -> ddl(
      s"communityId STRING, componentId STRING, communitySize BIGINT, internalEdgeCount BIGINT, algorithm STRING, parameters STRING, $P"
    ),
    "researcher_community" -> ddl(
      s"researcherId STRING, componentId STRING, communityId STRING, communitySize BIGINT, algorithm STRING, parameters STRING, $P"
    ),
    "researcher_bridge" -> ddl(
      s"researcherId STRING, communityId STRING, degree BIGINT, crossCommunityDegree BIGINT, distinctNeighbourCommunities BIGINT, distinctOtherCommunities BIGINT, participationCoefficient DOUBLE, bridgeRank INT, selected BOOLEAN, componentId STRING, algorithm STRING, parameters STRING, $P"
    ),
    "cross_community_edge" -> ddl(
      s"edgeId STRING, lowResearcherId STRING, highResearcherId STRING, weight DOUBLE, componentId STRING, lowCommunityId STRING, highCommunityId STRING, algorithm STRING, parameters STRING, $P"
    ),
    "benchmark_pair" -> ddl(
      s"pairId STRING, kind STRING, source STRING, target STRING, sourceComponentId STRING, targetComponentId STRING, status STRING, length INT, nodes ARRAY<STRING>, selectionSeed BIGINT, algorithm STRING, parameters STRING, $P"
    ),
    "path_hop" -> ddl(
      s"pairId STRING, hopIndex INT, fromResearcherId STRING, toResearcherId STRING, edgeId STRING, supportingWorkIds ARRAY<STRING>, supportingWorkCount BIGINT, algorithm STRING, parameters STRING, $P"
    ),
    "path_length_sample" -> ddl(
      s"source STRING, dist INT, reachable BIGINT, componentId STRING, algorithm STRING, parameters STRING, $P"
    )
  )

  /** Every `<round>.<table>.<column>` that a summary fact may cite. */
  def knownSourceColumns: Seq[String] =
    (Seq(
      SummaryTables.R1 -> Round1Schemas,
      SummaryTables.R2 -> Round2Schemas,
      SummaryTables.R3 -> Round3Schemas
    )
      .flatMap((label, schemas) =>
        schemas.flatMap((t, s) => s.fieldNames.map(c => s"$label.$t.$c"))
      ))
      .sorted

  def main(args: Array[String]): Unit =
    val cfg =
      Round4Config.parse(args.toSeq).fold(e => { System.err.println(e); sys.exit(2) }, identity)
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

  private def rowsOf(v: ujson.Value): Long = v match
    case ujson.Str(s) => s.toLong
    case ujson.Num(n) => n.toLong
    case other => throw IllegalStateException(s"not a count: $other")

  def run(spark: SparkSession, cfg: Round4Config): Boolean =
    val started = Instant.now()
    val ledger = InputLedger.start()
    val sidecarsWritten = mutable.LinkedHashMap.empty[String, String]
    val stageMetrics = StageMetricsListener()
    val planListener = PlanListener()
    spark.sparkContext.addSparkListener(stageMetrics)
    spark.listenerManager.register(planListener)
    val sc = spark.sparkContext
    val conf = sc.hadoopConfiguration
    val tablesUri = s"${cfg.outputUri}/tables"
    val exportUri = s"${cfg.outputUri}/export"
    val target = cfg.exportTargetUri
    def step(name: String): Unit =
      sc.setJobDescription(name)
      println(s"PHASE6R4 ${Instant.now()} step: $name")
    def num(l: Long): ujson.Value = ujson.Num(l.toDouble)
    def dbl(d: Double): ujson.Value = if d.isNaN || d.isInfinite then ujson.Null else ujson.Num(d)
    val counts = mutable.LinkedHashMap.empty[String, ujson.Value]
    def put(k: String, v: ujson.Value): Unit =
      counts(k) = v
      println(s"PHASE6R4 count $k = ${ujson.write(v)}")
    val invariants = mutable.ArrayBuffer.empty[Invariant]
    def record(
        name: String,
        scope: String,
        n: Long,
        hard: Boolean,
        d: String,
        ex: Seq[String] = Nil
    ): Unit =
      invariants += Invariant(name, scope, n, hard, d, ex)
      println(
        s"PHASE6R4 ${
            if ConstructionGuards.isGuard(name, scope) then "construction-guard" else "invariant"
          } $name [$scope] violations=$n ${
            if n == 0 then "PASS" else "FAIL"
          }${if hard then "" else " (soft)"}"
      )
    def check(name: String, scope: String, df: DataFrame, hard: Boolean, d: String): Long =
      val n = df.count()
      record(
        name,
        scope,
        n,
        hard,
        d,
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
    def listParquet(uri: String): Long =
      val p = HPath(URI(uri))
      val fs = p.getFileSystem(conf)
      if !fs.exists(p) then 0L
      else
        val it = fs.listFiles(p, true)
        var n = 0L
        while it.hasNext do if it.next().getPath.getName.endsWith(".parquet") then n += 1
        n
    def sha256(b: Array[Byte]) =
      MessageDigest.getInstance("SHA-256").digest(b).map(x => f"${x & 0xff}%02x").mkString

    // ---- Input identity -----------------------------------------------------------------------
    step("input manifests")
    def manifest(label: String, uri: String, runId: String, sha: String): ujson.Value =
      ledger.read(s"$uri/run-manifest.json", InputKind.Identity)
      val bytes = readBytes(s"$uri/run-manifest.json")
      val got = sha256(bytes)
      val m = ujson.read(String(bytes, StandardCharsets.UTF_8))
      record(
        s"$label-manifest-sha256",
        "-",
        if got == sha then 0 else 1,
        true,
        s"$label manifest SHA-256 equals the configured value",
        Seq(got)
      )
      record(
        s"$label-run-id",
        "-",
        if m("runId").str == runId then 0 else 1,
        true,
        s"$label run ID equals the configured value",
        Seq(m("runId").str)
      )
      record(
        s"$label-status",
        "-",
        if m("status").str == "COMPLETE" then 0 else 1,
        true,
        s"$label status is COMPLETE",
        Seq(m("status").str)
      )
      m
    val m1 = manifest("round1", cfg.round1Uri, cfg.round1RunId, cfg.round1ManifestSha256)
    val m2 = manifest("round2-flagged", cfg.round2Uri, cfg.round2RunId, cfg.round2ManifestSha256)
    val m3 = manifest("round3", cfg.round3Uri, cfg.round3RunId, cfg.round3ManifestSha256)
    def refs(m: ujson.Value, key: String, runId: String, sha: String): Int =
      m.obj
        .get(key)
        .fold(1)(r => if r("runId").str == runId && r("manifestSha256").str == sha then 0 else 1)
    record(
      "round2-references-round1",
      "-",
      refs(m2, "round1", cfg.round1RunId, cfg.round1ManifestSha256).toLong,
      true,
      "the round-2-flagged manifest names the same Round 1 run and manifest SHA-256"
    )
    record(
      "round3-references-round1",
      "-",
      refs(m3, "round1", cfg.round1RunId, cfg.round1ManifestSha256).toLong,
      true,
      "the Round 3 manifest names the same Round 1 run and manifest SHA-256"
    )
    record(
      "round3-references-round2-flagged",
      "-",
      refs(m3, "round2Flagged", cfg.round2RunId, cfg.round2ManifestSha256).toLong,
      true,
      "the Round 3 manifest names the same round-2-flagged run and manifest SHA-256"
    )
    val windows =
      m1("windows").arr.map(w => (w("startYear").num.toInt, w("endYear").num.toInt)).toSeq
    record(
      "windows-are-round1-windows",
      "-",
      (cfg.comparableWindows :+ cfg.baselineWindow).count(w => !windows.contains(w)).toLong,
      true,
      "every comparable window and the baseline window is a Round 1 window",
      Seq(windows.map((a, b) => s"$a-$b").mkString(","))
    )
    record(
      "baseline-not-a-peer-window",
      "-",
      Round4Config
        .validateWindows(cfg.comparableWindows, cfg.baselineWindow)
        .fold(_ => 1L, _ => 0L),
      true,
      "the baseline window is not a comparable window, contains them, and the comparable windows are disjoint"
    )
    val identityOk = invariants.forall(_.passed)

    // Every input read is recorded in the run's input ledger (findings M3, R3, R4, R6).
    def read(
        label: String,
        base: String,
        man: ujson.Value,
        table: String,
        schema: StructType
    ): DataFrame =
      val uri = s"$base/tables/$table"
      ledger.read(uri, InputKind.Parquet)
      val fileSchema = spark.read.parquet(uri).schema
      val partNames = Set(ModeCol, "windowStart", "windowEnd")
      // Compared without nullability (catalogString), names and types must match.
      val missing = schema.fields
        .filterNot(x => partNames(x.name))
        .filterNot(x =>
          fileSchema.fields
            .exists(g => g.name == x.name && g.dataType.catalogString == x.dataType.catalogString)
        )
      record(
        s"$label-schema.$table",
        "-",
        missing.length.toLong,
        true,
        s"columns of $label $table missing or of another type",
        missing.map(_.toString).toSeq
      )
      val df = spark.read.schema(schema).parquet(uri)
      // Counted on the whole table as stored, before the mode filter below (finding R3).
      val n = df.count()
      ledger.checkedCount(uri, n)
      val expected = rowsOf(man("counts")(s"table.$table")("rows"))
      record(
        s"$label-rows.$table",
        "-",
        math.abs(n - expected),
        true,
        s"|rows of $label $table - its manifest count|",
        Seq(s"read=$n manifest=$expected")
      )
      if schema.fieldNames.contains(ModeCol) then
        df.where(col(ModeCol).isin(cfg.includeProbabilisticMerges*))
      else df
    step("input tables")
    val in = mutable.LinkedHashMap.empty[String, DataFrame]
    if identityOk then
      Round1Schemas.foreach((t, s) => in(t) = read("round1", cfg.round1Uri, m1, t, s))
      Round2Schemas.foreach((t, s) => in(t) = read("round2-flagged", cfg.round2Uri, m2, t, s))
      Round3Schemas.foreach((t, s) => in(t) = read("round3", cfg.round3Uri, m3, t, s))
    val inputsOk = invariants.forall(_.passed)

    val inputUris =
      Seq(
        s"${cfg.round1Uri}/run-manifest.json",
        s"${cfg.round2Uri}/run-manifest.json",
        s"${cfg.round3Uri}/run-manifest.json"
      ) ++
        Round1Schemas.map(t => s"${cfg.round1Uri}/tables/${t._1}") ++
        Round2Schemas.map(t => s"${cfg.round2Uri}/tables/${t._1}") ++
        Round3Schemas.map(t => s"${cfg.round3Uri}/tables/${t._1}")
    val r1Inputs = m1("inputs")
    // Run-level rule (finding R3); the end-of-run audit compares it with a recount (R4).
    val inputRecordCount =
      ProvenanceCounts.inputRecordCount(inputUris, ledger.checkedCounts).getOrElse(0L)
    put("provenance.inputRecordCount", num(inputRecordCount))
    val runProvenance = Provenance
      .create(
        r1Inputs("datasetId").str,
        Some(r1Inputs("manifestVersion").str),
        Some(r1Inputs("manifestChecksum").str),
        cfg.configHash,
        Stage,
        cfg.gitCommit,
        inputUris,
        Seq(tablesUri, exportUri),
        inputRecordCount,
        0L,
        0L,
        Nil,
        Nil
      )
      .fold(e => throw IllegalStateException(s"run provenance: $e"), identity)

    def provenanceFor(name: String, uri: String, rows: Long): Unit =
      val prov = Provenance
        .create(
          runProvenance.datasetId,
          runProvenance.manifestVersion,
          runProvenance.manifestChecksum,
          cfg.configHash,
          s"$Stage/$name",
          cfg.gitCommit,
          inputUris,
          Seq(uri),
          inputRecordCount,
          rows,
          0L,
          Nil,
          Nil
        )
        .fold(e => throw IllegalStateException(s"$name provenance: $e"), identity)
      writeText(s"$uri/_provenance.json", Wire.encode(prov))
      sidecarsWritten(name) = s"$uri/_provenance.json"

    def stats(uri: String, back: DataFrame): (Long, ujson.Value) =
      val n = back.count()
      val hash = back
        .select(
          sum(
            xxhash64(back.columns.toSeq.filterNot(Parts.contains).map(col)*).cast("decimal(38,0)")
          )
        )
        .head()
        .get(0)
      n -> ujson.Obj(
        "rows" -> num(n),
        "parquetFiles" -> num(listParquet(uri)),
        "contentHashSum" -> String.valueOf(hash),
        "uri" -> uri
      )

    /** Round 4 analysis table (jobs 9, 10) under `tables/`. */
    val written = mutable.LinkedHashMap.empty[String, DataFrame]
    def writeTable(name: String, df: DataFrame): DataFrame =
      step(s"write $name")
      val uri = s"$tablesUri/$name"
      val back = TableIO.writeAndReadBack(spark, df, uri, Parts)
      val (n, s) = stats(uri, back)
      put(s"table.$name", s)
      provenanceFor(name, uri, n)
      written(name) = back
      back

    val summary = mutable.LinkedHashMap.empty[(String, String), Double]
    def sm(mode: Boolean, key: String, v: Double): Unit = summary((mode.toString, key)) = v
    def byMode(df: DataFrame, key: String): Unit =
      df.groupBy(ModeCol)
        .count()
        .collect()
        .foreach(r => sm(r.getBoolean(0), key, r.getLong(1).toDouble))

    val modes = cfg.includeProbabilisticMerges
    val (bs, be) = cfg.baselineWindow
    val roleCol = ExportLayout.roleColumn(col(ModeCol))
    val modesDf = spark.createDataFrame(
      modes.map(m => Row(m)).asJava,
      StructType(Seq(StructField(ModeCol, BooleanType, nullable = false)))
    )
    val windowsDf = spark.createDataFrame(
      windows.map((a, b) => Row(a, b)).asJava,
      StructType(
        Seq(StructField("windowStart", IntegerType), StructField("windowEnd", IntegerType))
      )
    )
    def withBaseline(df: DataFrame): DataFrame =
      df.withColumn("windowStart", lit(bs)).withColumn("windowEnd", lit(be))
    def perMode(df: DataFrame): DataFrame = df.crossJoin(broadcast(modesDf))
    def inWin(df: DataFrame, m: Boolean, w: (Int, Int)): DataFrame =
      df.where(col(ModeCol) === m && col("windowStart") === w._1 && col("windowEnd") === w._2)
    def windowLabel(w: (Int, Int)) = s"${w._1}-${w._2}"
    def isComparable(s: Column, e: Column): Column =
      cfg.comparableWindows.map((x, y) => s === x && e === y).reduce(_ || _)

    if inputsOk then
      val metrics = in("researcher_metrics").persist(StorageLevel.MEMORY_AND_DISK)
      val flags = ExportLayout.flagsOf(metrics).persist(StorageLevel.MEMORY_AND_DISK)
      val researcher = in("researcher")
      val work = in("work")
      val authored = in("authored")
      val edges = in("coauthor_edge")
      val rComp = in("researcher_component")
      val rComm = in("researcher_community")
      val component = in("component")
      val community = in("community")

      // ==== Job 9: window comparison ===========================================================
      step("job 9 window profile")
      val sizes = component
        .select(
          lit("component").as("kind"),
          col("componentId").as("groupId"),
          col("componentSize").as("groupSize"),
          col(ModeCol),
          col("windowStart"),
          col("windowEnd")
        )
        .unionByName(
          community.select(
            lit("community").as("kind"),
            col("communityId").as("groupId"),
            col("communitySize").as("groupSize"),
            col(ModeCol),
            col("windowStart"),
            col("windowEnd")
          )
        )
      val membership = rComp
        .select(
          col("researcherId"),
          lit("component").as("kind"),
          col("componentId").as("groupId"),
          col(ModeCol),
          col("windowStart"),
          col("windowEnd")
        )
        .unionByName(
          rComm.select(
            col("researcherId"),
            lit("community").as("kind"),
            col("communityId").as("groupId"),
            col(ModeCol),
            col("windowStart"),
            col("windowEnd")
          )
        )
      val roleOfWindow =
        when(
          col("windowStart") === bs && col("windowEnd") === be,
          lit("baseline (contains the comparable windows; not a peer period)")
        )
          .otherwise(lit("comparable"))
      val profile = metrics
        .groupBy(Parts.map(col)*)
        .agg(
          count(lit(1)).as("researchers"),
          sum(when(col("coreContractViolation"), 1L).otherwise(0L)).as("flaggedResearchers")
        )
        .join(edges.groupBy(Parts.map(col)*).agg(count(lit(1)).as("coauthorEdges")), Parts, "left")
        .join(
          component
            .groupBy(Parts.map(col)*)
            .agg(
              count(lit(1)).as("components"),
              max("componentSize").as("largestComponentSize"),
              sum(when(col("componentSize") === 1, 1L).otherwise(0L)).as("singletonComponents")
            ),
          Parts,
          "left"
        )
        .join(
          community
            .groupBy(Parts.map(col)*)
            .agg(
              count(lit(1)).as("communitiesApproximate"),
              sum(when(col("communitySize") === 1, 1L).otherwise(0L)).as("singletonCommunities"),
              sum(when(col("communitySize") >= SummaryTables.MinGroupSize, 1L).otherwise(0L))
                .as("multiMemberCommunitiesApproximate"),
              max("communitySize").as("largestCommunitySize")
            ),
          Parts,
          "left"
        )
        .withColumn("windowRole", roleOfWindow)
        .withColumn(
          "sourceColumns",
          array(
            Seq(
              "round-2-flagged.researcher_metrics.researcherId",
              "round-2-flagged.researcher_metrics.coreContractViolation",
              "round-1.coauthor_edge.edgeId",
              "round-2-flagged.component.componentId",
              "round-2-flagged.component.componentSize",
              "round-3.community.communityId",
              "round-3.community.communitySize"
            ).map(lit)*
          )
        )
        .withColumn("coreContractViolation", col("flaggedResearchers") > 0)
        .withColumn("brokenRules", lit(null).cast(ArrayType(StringType)))
        .withColumn("flaggedResearcherCount", col("flaggedResearchers"))
        .withColumn(
          "metricsFlagScope",
          lit(
            "researcher_metrics rows of this mode and window; flagged rows are counted in researchers (not excluded); brokenRules not aggregated here (null)"
          )
        )
      val profileT = writeTable("window_profile", profile)
      profileT
        .orderBy(col(ModeCol), col("windowStart"))
        .collect()
        .foreach { r =>
          val m = r.getAs[Boolean](ModeCol)
          val w = s"${r.getAs[Int]("windowStart")}-${r.getAs[Int]("windowEnd")}"
          put(
            s"[$m/$w] job9.profile",
            ujson.Obj(
              "windowRole" -> r.getAs[String]("windowRole"),
              "researchers" -> num(r.getAs[Long]("researchers")),
              "flaggedResearchers" -> num(r.getAs[Long]("flaggedResearchers")),
              "coauthorEdges" -> num(r.getAs[Long]("coauthorEdges")),
              "components" -> num(r.getAs[Long]("components")),
              "largestComponentSize" -> num(r.getAs[Long]("largestComponentSize")),
              "singletonComponents" -> num(r.getAs[Long]("singletonComponents")),
              "communitiesApproximate" -> num(r.getAs[Long]("communitiesApproximate")),
              "singletonCommunities" -> num(r.getAs[Long]("singletonCommunities")),
              "multiMemberCommunitiesApproximate" -> num(
                r.getAs[Long]("multiMemberCommunitiesApproximate")
              )
            )
          )
          Seq(
            "researchers",
            "coauthorEdges",
            "components",
            "largestComponentSize",
            "communitiesApproximate",
            "multiMemberCommunitiesApproximate",
            "flaggedResearchers"
          )
            .foreach(k => sm(m, s"job9.$w.$k", r.getAs[Long](k).toDouble))
        }

      step("job 9 peer comparisons")
      val ComparisonSchema = ddl(
        s"kind STRING, comparisonKind STRING, inclusionRule STRING, compareWindowStart INT, compareWindowEnd INT, sizeA BIGINT, sizeB BIGINT, intersection BIGINT, `union` BIGINT, jaccard DOUBLE, retainedShareOfA DOUBLE, retainedShareOfB DOUBLE, retainedResearchers BIGINT, groupsA BIGINT, groupsB BIGINT, pairsTogetherA BIGINT, pairsTogetherB BIGINT, pairsTogetherBoth BIGINT, shareOfAPairsKeptTogether DOUBLE, shareOfBPairsAlreadyTogether DOUBLE, adjustedRandIndex DOUBLE, weightedBestMatchJaccardAtoB DOUBLE, weightedBestMatchJaccardBtoA DOUBLE, groupIdsAlsoUsedInB BIGINT, groupIdsAlsoUsedInBWithOtherMembers BIGINT, flaggedResearchersA BIGINT, flaggedResearchersB BIGINT, sourceColumns ARRAY<STRING>, $P"
      )
      val Rules = Map(
        "researchers" -> "A and B = researchers with at least one work in the window (a researcher_metrics row of that window; flagged rows included). intersection = present in both windows; Jaccard = |A and B| / |A or B|.",
        "coauthor-pairs" -> "A and B = researcher pairs (lowResearcherId, highResearcherId) with a coauthor_edge in the window (possible_same is never an edge). Pairs are compared, not edge IDs, because an edge ID hashes its window. intersection = pair has an edge in both windows.",
        "coauthor-pairs-retained" -> "Only pairs whose two researchers are present in both windows. A and B = such pairs with a coauthor_edge in A and in B.",
        "component" -> "Only researchers present in both windows (flagged rows included). Each side's connected components are restricted to them and compared by member overlap (contingency table, pair counting, best match by shared members), never by componentId equality: componentId is the smallest member ID in that window, a window-local name.",
        "community" -> "Only researchers present in both windows (flagged rows included). Each side's label-propagation communities (approximate, algorithm-dependent) are restricted to them and compared by member overlap, never by communityId equality: a community ID is the label that won in that window, a window-local name."
      )
      val Sources = Map(
        "researchers" -> Seq("round-2-flagged.researcher_metrics.researcherId"),
        "coauthor-pairs" -> Seq(
          "round-1.coauthor_edge.lowResearcherId",
          "round-1.coauthor_edge.highResearcherId"
        ),
        "coauthor-pairs-retained" -> Seq(
          "round-1.coauthor_edge.lowResearcherId",
          "round-1.coauthor_edge.highResearcherId",
          "round-2-flagged.researcher_metrics.researcherId"
        ),
        "component" -> Seq(
          "round-2-flagged.researcher_component.researcherId",
          "round-2-flagged.researcher_component.componentId"
        ),
        "community" -> Seq(
          "round-3.researcher_community.researcherId",
          "round-3.researcher_community.communityId"
        )
      )
      val compRows = mutable.ArrayBuffer.empty[Row]
      val bestMatches = mutable.ArrayBuffer.empty[DataFrame]
      // The best-match frames WindowComparison.compare caches; released after group_best_match.
      val matchCaches = mutable.ArrayBuffer.empty[DataFrame]
      for
        m <- modes
        (a, b) <- Round4Config.peerPairs(cfg.comparableWindows)
      do
        val scope = s"$m/${windowLabel(a)} vs ${windowLabel(b)}"
        step(s"[$scope] job 9 compare")
        val ra = inWin(metrics, m, a).select("researcherId")
        val rb = inWin(metrics, m, b).select("researcherId")
        val fa = inWin(metrics, m, a).where(col("coreContractViolation")).count()
        val fb = inWin(metrics, m, b).where(col("coreContractViolation")).count()
        val retained = ra.join(rb, "researcherId").persist(StorageLevel.MEMORY_AND_DISK)
        def pairsOf(w: (Int, Int)) =
          inWin(edges, m, w).select("lowResearcherId", "highResearcherId")
        def retainedPairs(w: (Int, Int)) =
          pairsOf(w)
            .join(retained.select(col("researcherId").as("lowResearcherId")), "lowResearcherId")
            .join(retained.select(col("researcherId").as("highResearcherId")), "highResearcherId")
        def setRow(kind: String, o: WindowComparison.SetOverlap): Row =
          Row.fromSeq(
            Seq(
              kind,
              "peer",
              Rules(kind),
              b._1,
              b._2,
              o.sizeA,
              o.sizeB,
              o.intersection,
              o.union,
              o.jaccard,
              o.retainedShareOfA,
              if o.sizeB == 0 then Double.NaN else o.intersection.toDouble / o.sizeB
            ) ++
              Seq.fill(13)(null) ++ Seq(fa, fb, Sources(kind), m, a._1, a._2)
          )
        val ro = WindowComparison.setOverlap(ra, rb)
        val po = WindowComparison.setOverlap(pairsOf(a), pairsOf(b))
        val pr = WindowComparison.setOverlap(retainedPairs(a), retainedPairs(b))
        compRows ++= Seq(
          setRow("researchers", ro),
          setRow("coauthor-pairs", po),
          setRow("coauthor-pairs-retained", pr)
        )
        put(
          s"[$scope] job9.sets",
          ujson.Obj(
            "researchers" -> ujson.Obj(
              "A" -> num(ro.sizeA),
              "B" -> num(ro.sizeB),
              "both" -> num(ro.intersection),
              "jaccard" -> dbl(ro.jaccard)
            ),
            "coauthorPairs" -> ujson.Obj(
              "A" -> num(po.sizeA),
              "B" -> num(po.sizeB),
              "both" -> num(po.intersection),
              "jaccard" -> dbl(po.jaccard)
            ),
            "coauthorPairsRetained" -> ujson.Obj(
              "A" -> num(pr.sizeA),
              "B" -> num(pr.sizeB),
              "both" -> num(pr.intersection),
              "jaccard" -> dbl(pr.jaccard)
            )
          )
        )
        val key = s"job9.${windowLabel(a)}~${windowLabel(b)}"
        sm(m, s"$key.researchers.jaccard", ro.jaccard)
        sm(m, s"$key.coauthorPairs.jaccard", po.jaccard)
        sm(m, s"$key.coauthorPairsRetained.jaccard", pr.jaccard)
        for kind <- Seq("component", "community") do
          def mem(w: (Int, Int)) =
            inWin(membership.where(col("kind") === kind), m, w).select("researcherId", "groupId")
          val (g, ab, ba) = WindowComparison.compare(mem(a), mem(b))
          record(
            s"job9-retained-consistent.$kind",
            scope,
            math.abs(g.retained - ro.intersection),
            true,
            "researchers in the group contingency table = researchers present in both windows"
          )
          val bIds = inWin(sizes.where(col("kind") === kind), m, b)
            .select(col("groupId").as("bestMatchGroupIdIfSameId"))
          val shared = ab.join(bIds, ab("groupId") === bIds("bestMatchGroupIdIfSameId"))
          val sharedCount = shared.count()
          val sharedOther = shared
            .where(col("bestMatchGroupId") =!= col("groupId") || col("jaccard") < 1.0)
            .count()
          compRows += Row.fromSeq(
            Seq(
              kind,
              "peer",
              Rules(kind),
              b._1,
              b._2,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              g.retained,
              g.groupsA,
              g.groupsB,
              g.pairsTogetherA,
              g.pairsTogetherB,
              g.pairsTogetherBoth,
              g.shareOfAPairsKeptTogether,
              g.shareOfBPairsAlreadyTogether,
              g.adjustedRandIndex,
              g.weightedBestMatchJaccardAtoB,
              g.weightedBestMatchJaccardBtoA,
              sharedCount,
              sharedOther,
              fa,
              fb,
              Sources(kind),
              m,
              a._1,
              a._2
            )
          )
          put(
            s"[$scope] job9.$kind",
            ujson.Obj(
              "retainedResearchers" -> num(g.retained),
              "groupsA" -> num(g.groupsA),
              "groupsB" -> num(g.groupsB),
              "pairsTogetherA" -> num(g.pairsTogetherA),
              "pairsTogetherB" -> num(g.pairsTogetherB),
              "pairsTogetherBoth" -> num(g.pairsTogetherBoth),
              "shareOfAPairsKeptTogether" -> dbl(g.shareOfAPairsKeptTogether),
              "shareOfBPairsAlreadyTogether" -> dbl(g.shareOfBPairsAlreadyTogether),
              "adjustedRandIndex" -> dbl(g.adjustedRandIndex),
              "weightedBestMatchJaccardAtoB" -> dbl(g.weightedBestMatchJaccardAtoB),
              "weightedBestMatchJaccardBtoA" -> dbl(g.weightedBestMatchJaccardBtoA),
              "groupIdsAlsoUsedInB" -> num(sharedCount),
              "groupIdsAlsoUsedInBWithOtherMembers" -> num(sharedOther)
            )
          )
          sm(m, s"$key.$kind.shareOfAPairsKeptTogether", g.shareOfAPairsKeptTogether)
          sm(m, s"$key.$kind.adjustedRandIndex", g.adjustedRandIndex)
          sm(m, s"$key.$kind.weightedBestMatchJaccardAtoB", g.weightedBestMatchJaccardAtoB)
          def tagged(d: DataFrame, dir: String, from: (Int, Int), to: (Int, Int)) =
            d.withColumn("kind", lit(kind))
              .withColumn("direction", lit(dir))
              .withColumn("toWindowStart", lit(to._1))
              .withColumn("toWindowEnd", lit(to._2))
              .withColumn(ModeCol, lit(m))
              .withColumn("windowStart", lit(from._1))
              .withColumn("windowEnd", lit(from._2))
          bestMatches += tagged(ab, "earlier-to-later", a, b)
          bestMatches += tagged(ba, "later-to-earlier", b, a)
          matchCaches ++= Seq(ab, ba)
        retained.unpersist()

      val comparison = spark
        .createDataFrame(compRows.asJava, ComparisonSchema)
        .withColumn(
          "coreContractViolation",
          col("flaggedResearchersA") > 0 || col("flaggedResearchersB") > 0
        )
        .withColumn("brokenRules", lit(null).cast(ArrayType(StringType)))
        .withColumn("flaggedResearcherCount", col("flaggedResearchersA"))
        .withColumn(
          "metricsFlagScope",
          lit(
            "flaggedResearcherCount = flagged researcher_metrics rows of window A (partition window); flaggedResearchersA/B per side; flagged rows are included in every comparison; brokenRules not aggregated here (null)"
          )
        )
      val comparisonT = writeTable("window_comparison", comparison)
      check(
        "peer-comparison-excludes-baseline",
        "-",
        comparisonT.where(
          col("comparisonKind") === "peer" &&
            ((col("windowStart") === bs && col("windowEnd") === be) ||
              (col("compareWindowStart") === bs && col("compareWindowEnd") === be))
        ),
        hard = true,
        "peer comparisons that involve the baseline window (it is never a peer period)"
      )
      check(
        "peer-comparison-windows-are-comparable",
        "-",
        comparisonT.where(
          !isComparable(col("windowStart"), col("windowEnd")) ||
            !isComparable(col("compareWindowStart"), col("compareWindowEnd"))
        ),
        hard = true,
        "peer comparison rows whose windows are not both comparable windows"
      )

      step("job 9 best matches")
      val bm = bestMatches
        .reduce(_ unionByName _)
        .join(
          sizes.select(
            col("kind"),
            col("groupId"),
            col("groupSize"),
            col(ModeCol),
            col("windowStart"),
            col("windowEnd")
          ),
          Seq("kind", "groupId") ++ Parts,
          "left"
        )
        .join(
          sizes.select(
            col("kind"),
            col("groupId").as("bestMatchGroupId"),
            col("groupSize").as("bestMatchGroupSize"),
            col(ModeCol),
            col("windowStart").as("toWindowStart"),
            col("windowEnd").as("toWindowEnd")
          ),
          Seq("kind", "bestMatchGroupId", ModeCol, "toWindowStart", "toWindowEnd"),
          "left"
        )
        .withColumn(
          "inclusionRule",
          lit(
            "retainedSize, overlap and jaccard count only researchers present in both windows; groupSize and bestMatchGroupSize are full sizes in their own window; best match = most shared retained members, then higher Jaccard, then smaller ID"
          )
        )
      val bmFlagged = ExportLayout.forGroup(
        bm,
        membership,
        flags,
        Seq("kind", "groupId"),
        "members of the from-window group"
      )
      val bmT = writeTable("group_best_match", bmFlagged)
      check(
        "best-match-overlap-bounded",
        "-",
        bmT.where(
          col("overlap") > col("retainedSize") || col("overlap") > col(
            "bestMatchRetainedSize"
          ) || col("jaccard") > 1.0 || col("jaccard") <= 0.0
        ),
        hard = true,
        "best matches with overlap above a retained size or Jaccard outside (0, 1]"
      )
      // group_best_match is written and re-read from disk; the cached inputs are no longer needed.
      matchCaches.foreach(_.unpersist())

      step("job 9 baseline containment")
      val shareRows = for
        m <- modes
        w <- cfg.comparableWindows
      yield
        val r = WindowComparison.setOverlap(
          inWin(metrics, m, w).select("researcherId"),
          inWin(metrics, m, cfg.baselineWindow).select("researcherId")
        )
        val p = WindowComparison.setOverlap(
          inWin(edges, m, w).select("lowResearcherId", "highResearcherId"),
          inWin(edges, m, cfg.baselineWindow).select("lowResearcherId", "highResearcherId")
        )
        record(
          s"window-inside-baseline.researchers",
          s"$m/${windowLabel(w)}",
          r.sizeA - r.intersection,
          true,
          "researchers of a comparable window missing from the baseline window"
        )
        record(
          s"window-inside-baseline.coauthor-pairs",
          s"$m/${windowLabel(w)}",
          p.sizeA - p.intersection,
          true,
          "coauthor pairs of a comparable window missing from the baseline window"
        )
        val flagged = inWin(metrics, m, w).where(col("coreContractViolation")).count()
        Row(
          "containment in the baseline (not a peer comparison)",
          bs,
          be,
          r.sizeA,
          r.sizeB,
          r.retainedShareOfA,
          if r.sizeB == 0 then Double.NaN else r.intersection.toDouble / r.sizeB,
          p.sizeA,
          p.sizeB,
          if p.sizeB == 0 then Double.NaN else p.intersection.toDouble / p.sizeB,
          Seq(
            "round-2-flagged.researcher_metrics.researcherId",
            "round-1.coauthor_edge.lowResearcherId",
            "round-1.coauthor_edge.highResearcherId"
          ),
          flagged > 0,
          null,
          flagged,
          "flagged researcher_metrics rows of the comparable window (included)",
          m,
          w._1,
          w._2
        )
      writeTable(
        "window_baseline_share",
        spark.createDataFrame(
          shareRows.asJava,
          ddl(
            s"comparisonKind STRING, baselineWindowStart INT, baselineWindowEnd INT, windowResearchers BIGINT, baselineResearchers BIGINT, windowResearchersInBaselineShare DOUBLE, baselineResearchersInWindowShare DOUBLE, windowCoauthorPairs BIGINT, baselineCoauthorPairs BIGINT, baselinePairsInWindowShare DOUBLE, sourceColumns ARRAY<STRING>, coreContractViolation BOOLEAN, brokenRules ARRAY<STRING>, flaggedResearcherCount BIGINT, metricsFlagScope STRING, $P"
          )
        )
      )

      // ==== Job 10: summaries ==================================================================
      step("job 10 inputs")
      val k = cfg.summaryTopK
      val names = researcher
        .select("researcherId", ModeCol, "displayName", "orcid")
        .persist(StorageLevel.MEMORY_AND_DISK)
      val instNamesLong = researcher
        .select(
          col("researcherId"),
          col(ModeCol),
          explode(col("institutionIds")).as("institutionId")
        )
        .join(in("institution").select(col("institutionId"), col("name")), Seq("institutionId"))
        .select("researcherId", ModeCol, "name")
        .distinct()
        .persist(StorageLevel.MEMORY_AND_DISK)
      val instNames = SummaryTables.topNames(
        instNamesLong.withColumn("n", lit(1L)),
        Seq("researcherId", ModeCol),
        "name",
        "n",
        k
      )
      val topicName = in("topic").select(col("topicId"), col("name").as("topicName"))
      val workTopics = work
        .select(col("workId"), col(ModeCol), col("year"), explode(col("topicIds")).as("topicId"))
        .join(topicName, Seq("topicId"))
        .persist(StorageLevel.MEMORY_AND_DISK)
      // (researcher, window, topic, works): the works of the researcher in the window that carry the topic.
      val researcherTopicCounts = authored
        .select("researcherId", "workId", ModeCol)
        .join(workTopics, Seq("workId", ModeCol))
        .join(broadcast(windowsDf), col("year").between(col("windowStart"), col("windowEnd")))
        .groupBy((Seq("researcherId", "topicName") ++ Parts).map(col)*)
        .agg(countDistinct("workId").as("n"))
        .persist(StorageLevel.MEMORY_AND_DISK)
      val researcherTopics = SummaryTables.topNames(
        researcherTopicCounts,
        Seq("researcherId") ++ Parts,
        "topicName",
        "n",
        k
      )

      step("job 10 researcher summaries")
      val rs = SummaryTables.researcher(
        metrics,
        names,
        rComm.select(
          Seq("researcherId", "communityId", "communitySize").map(col) ++ Parts.map(col)*
        ),
        in("researcher_bridge").select(
          Seq("researcherId", "participationCoefficient").map(col) ++ Parts.map(col)*
        ),
        instNames,
        researcherTopics
      )
      val rsT = writeTable("researcher_summary", rs)

      step("job 10 community summaries")
      val groupMembers = rComm
        .where(col("communitySize") >= SummaryTables.MinGroupSize)
        .select(Seq("researcherId", "communityId").map(col) ++ Parts.map(col)*)
      val cross = in("cross_community_edge")
        .select(
          explode(array(col("lowCommunityId"), col("highCommunityId"))).as("communityId") +: Parts
            .map(col)*
        )
        .groupBy((Seq("communityId") ++ Parts).map(col)*)
        .agg(count(lit(1)).as("crossCommunityEdges"))
      val memberNames = SummaryTables.topNames(
        groupMembers
          .join(
            metrics.select(Seq("researcherId", "weightedDegree").map(col) ++ Parts.map(col)*),
            Seq("researcherId") ++ Parts
          )
          .join(
            names.select("researcherId", ModeCol, "displayName"),
            Seq("researcherId", ModeCol),
            "left"
          )
          .withColumn(
            "label",
            concat(
              coalesce(col("displayName"), lit(Summaries.NotAvailable)),
              lit(" ("),
              col("researcherId"),
              lit(")")
            )
          ),
        Seq("communityId") ++ Parts,
        "label",
        "weightedDegree",
        k
      )
      val commTopics = SummaryTables.topNames(
        groupMembers
          .join(researcherTopicCounts, Seq("researcherId") ++ Parts)
          .groupBy((Seq("communityId", "topicName") ++ Parts).map(col)*)
          .agg(sum("n").as("n")),
        Seq("communityId") ++ Parts,
        "topicName",
        "n",
        k
      )
      val commInst = SummaryTables.topNames(
        groupMembers
          .join(instNamesLong, Seq("researcherId", ModeCol))
          .groupBy((Seq("communityId", "name") ++ Parts).map(col)*)
          .agg(count(lit(1)).as("n")),
        Seq("communityId") ++ Parts,
        "name",
        "n",
        k
      )
      val cs = SummaryTables.community(
        community,
        component.select(Seq("componentId", "componentSize").map(col) ++ Parts.map(col)*),
        cross,
        memberNames,
        commTopics,
        commInst,
        ExportLayout.groupFlags(groupMembers, flags, Seq("communityId"))
      )
      val csT = writeTable("community_summary", cs)

      step("job 10 paper summaries")
      val baselineWork = withBaseline(work).where(col("year").between(bs, be))
      val excludedWorks = work.where(col("year").isNull || !col("year").between(bs, be)).count()
      record(
        "paper-summary-undated-or-outside-baseline",
        "-",
        excludedWorks,
        false,
        "works without a year or outside the baseline window get no paper summary (counted, not hidden)"
      )
      val venueNames = SummaryTables.topNames(
        work
          .select(col("workId"), col(ModeCol), explode(col("venueIds")).as("venueId"))
          .join(in("venue").select("venueId", "name"), Seq("venueId"))
          .withColumn("n", lit(1L)),
        Seq("workId", ModeCol),
        "name",
        "n",
        k
      )
      val workTopicNames = SummaryTables.topNames(
        workTopics.withColumn("n", lit(1L)),
        Seq("workId", ModeCol),
        "topicName",
        "n",
        k
      )
      val authorsOfWork = authored
        .select("researcherId", "workId", "minPosition", ModeCol)
        .join(
          names.select("researcherId", ModeCol, "displayName"),
          Seq("researcherId", ModeCol),
          "left"
        )
        .withColumn(
          "label",
          concat(
            coalesce(col("displayName"), lit(Summaries.NotAvailable)),
            lit(" ("),
            col("researcherId"),
            lit(")")
          )
        )
        .withColumn("n", -col("minPosition"))
      val authorNames =
        SummaryTables.topNames(authorsOfWork, Seq("workId", ModeCol), "label", "n", k)
      val workMembers = withBaseline(authored.select("researcherId", "workId", ModeCol))
      val paperFlags = ExportLayout.groupFlags(workMembers, flags, Seq("workId"))
      val ps = SummaryTables
        .paper(baselineWork, venueNames, workTopicNames, authorNames)
        .join(paperFlags, Seq("workId") ++ Parts, "left")
        .withColumn(
          "metricsFlagScope",
          lit(
            "authors' researcher_metrics rows in the baseline window of this mode; flagged rows included"
          )
        )
      val psT = writeTable("paper_summary", ps)

      step("job 10 topic summaries")
      val topicStats = workTopics
        .groupBy("topicId", ModeCol)
        .agg(
          countDistinct("workId").as("workCount"),
          min("year").as("firstYear"),
          max("year").as("lastYear")
        )
        .join(
          workTopics
            .join(authored.select("researcherId", "workId", ModeCol), Seq("workId", ModeCol))
            .groupBy("topicId", ModeCol)
            .agg(countDistinct("researcherId").as("researcherCount")),
          Seq("topicId", ModeCol),
          "left"
        )
      val parents = in("topic")
        .select(col("topicId"), col("parentTopicId"))
        .join(
          in("topic").select(col("topicId").as("parentTopicId"), col("name").as("parentName")),
          Seq("parentTopicId")
        )
        .select("topicId", "parentName")
      val topicMembers = withBaseline(
        workTopics
          .select("topicId", "workId", ModeCol)
          .join(authored.select("researcherId", "workId", ModeCol), Seq("workId", ModeCol))
      )
      val ts = SummaryTables
        .topic(withBaseline(perMode(in("topic"))), topicStats, parents)
        .join(
          ExportLayout.groupFlags(topicMembers, flags, Seq("topicId")),
          Seq("topicId") ++ Parts,
          "left"
        )
        .withColumn(
          "metricsFlagScope",
          lit(
            "researcher_metrics rows (baseline window) of the authors of works with this topic; flagged rows included"
          )
        )
      val tsT = writeTable("topic_summary", ts)

      step("job 10 path summaries")
      val hopWorks = in("path_hop")
        .select(
          col("pairId"),
          col("hopIndex"),
          explode(col("supportingWorkIds")).as("workId"),
          col(ModeCol),
          col("windowStart"),
          col("windowEnd")
        )
        .join(work.select("workId", ModeCol, "year", "title"), Seq("workId", ModeCol), "left")
        .groupBy((Seq("pairId", "hopIndex") ++ Parts).map(col)*)
        .agg(min(struct(col("year"), col("workId"), col("title"))).as("first"))
      val hops = in("path_hop")
        .join(hopWorks, Seq("pairId", "hopIndex") ++ Parts, "left")
        .join(
          names.select(
            col("researcherId").as("fromResearcherId"),
            col(ModeCol),
            col("displayName").as("fromName")
          ),
          Seq("fromResearcherId", ModeCol),
          "left"
        )
        .join(
          names.select(
            col("researcherId").as("toResearcherId"),
            col(ModeCol),
            col("displayName").as("toName")
          ),
          Seq("toResearcherId", ModeCol),
          "left"
        )
        .select(
          (Seq(
            col("pairId"),
            col("hopIndex"),
            col("fromResearcherId"),
            col("toResearcherId"),
            col("fromName"),
            col("toName"),
            col("edgeId"),
            col("supportingWorkCount"),
            col("first.workId").as("firstWorkId"),
            col("first.title").as("firstWorkTitle"),
            col("first.year").as("firstWorkYear")
          ) ++ Parts.map(col))*
        )
      val pathS = ExportLayout.forPair(
        SummaryTables.path(in("benchmark_pair"), hops, names),
        flags,
        "source",
        "target",
        "researcher_metrics rows of the pair's two researchers in this mode and window (flagged when either is flagged)"
      )
      val pathT = writeTable("path_summary", pathS)

      // ---- Job 10 invariants ----
      val known = knownSourceColumns
      for (name, t) <- Seq(
          "researcher_summary" -> rsT,
          "community_summary" -> csT,
          "paper_summary" -> psT,
          "topic_summary" -> tsT,
          "path_summary" -> pathT
        )
      do
        check(
          "summary-number-has-source",
          name,
          t.select(
            col("summary"),
            Summaries.untracedNumbers(col("summary"), col("facts")).as("untraced")
          ).where(size(col("untraced")) > 0),
          hard = true,
          "summaries with a digit run that occurs in no fact value (every number must come from a fact with source columns)"
        )
        check(
          "summary-fact-source-known",
          name,
          t.select(Summaries.unknownSources(col("facts"), known).as("bad"))
            .where(size(col("bad")) > 0),
          hard = true,
          "facts with no source column or a source column that is not a column of a read input table"
        )
        byMode(t, s"job10.$name.rows")
      check(
        "community-summary-no-singletons",
        "-",
        csT.where(col("communitySize") < SummaryTables.MinGroupSize),
        hard = true,
        "community summaries for singleton communities (a singleton is not a group)"
      )
      check(
        "community-summary-labelled-approximate",
        "-",
        csT.where(!col("summary").startsWith("Approximate community (label propagation")),
        hard = true,
        "community summaries not labelled approximate and algorithm-dependent"
      )
      val singletonsExcluded = community.where(col("communitySize") < SummaryTables.MinGroupSize)
      byMode(singletonsExcluded, "job10.singletonCommunitiesWithoutSummary")
      def factValue(name: String) =
        filter(col("facts"), x => x.getField("name") === name).getItem(0).getField("value")
      check(
        "not-available-when-topic-missing",
        "paper_summary",
        psT
          .join(work.select("workId", ModeCol, "topicIds"), Seq("workId", ModeCol))
          .where(
            (size(col("topicIds")) === 0) =!= (factValue("topics") === Summaries.NotAvailable)
          ),
        hard = true,
        "paper summaries whose topics fact is 'not available' exactly when the work has no topic"
      )
      check(
        "not-available-when-institution-missing",
        "researcher_summary",
        rsT
          .join(
            researcher.select("researcherId", ModeCol, "institutionIds"),
            Seq("researcherId", ModeCol)
          )
          .where(
            (size(col("institutionIds")) === 0) =!= (factValue(
              "institutions"
            ) === Summaries.NotAvailable)
          ),
        hard = true,
        "researcher summaries whose institutions fact is 'not available' exactly when the researcher has no institution"
      )
      for m <- modes do
        val n = pathT.where(col(ModeCol) === m).count()
        record(
          "benchmark-summaries-20-per-mode",
          m.toString,
          math.abs(n - 20L),
          true,
          "path summaries per mode = the 20 Round 3 benchmark pairs",
          Seq(s"rows=$n")
        )
        val crossPairs = in("benchmark_pair")
          .where(col(ModeCol) === m && col("kind") === "cross-component")
          .count()
        val noPath = pathT
          .where(
            col(ModeCol) === m && col("summary").contains(
              "no path, because the two researchers are in different connected components"
            )
          )
          .count()
        record(
          "no-path-summaries-are-cross-component-pairs",
          m.toString,
          math.abs(noPath - crossPairs),
          true,
          "path summaries stating 'no path' (different components) = cross-component benchmark pairs",
          Seq(s"noPath=$noPath crossComponentPairs=$crossPairs")
        )
        sm(m, "job10.path_summary.noPath", noPath.toDouble)
      byMode(
        rsT.where(factValue("institutions") === Summaries.NotAvailable),
        "job10.researcher_summary.institutionsNotAvailable"
      )
      byMode(
        rsT.where(factValue("topics") === Summaries.NotAvailable),
        "job10.researcher_summary.topicsNotAvailable"
      )
      byMode(
        psT.where(factValue("topics") === Summaries.NotAvailable),
        "job10.paper_summary.topicsNotAvailable"
      )
      byMode(
        psT.where(factValue("venues") === Summaries.NotAvailable),
        "job10.paper_summary.venuesNotAvailable"
      )
      byMode(rsT.where(col("coreContractViolation")), "job10.researcher_summary.flagged")
      put(
        "job10.examples",
        ujson.Obj.from(
          Seq(
            "researcher_summary" -> rsT,
            "community_summary" -> csT,
            "paper_summary" -> psT,
            "topic_summary" -> tsT,
            "path_summary" -> pathT
          ).map { (n, t) =>
            n -> ujson.Arr.from(
              t.where(col(ModeCol) === modes.head)
                .orderBy(xxhash64(col("summary")))
                .select("summary", "sourceColumns")
                .limit(2)
                .collect()
                .map(r =>
                  ujson.Obj(
                    "summary" -> r.getString(0),
                    "sourceColumns" -> ujson.Arr.from(r.getSeq[String](1).map(ujson.Str(_)))
                  )
                )
            )
          }
        )
      )

      // ==== Job 11: export =====================================================================
      // Job 10 caches are not used by job 11 (job 11 reads the written job 10 tables).
      Seq(names, instNamesLong, workTopics, researcherTopicCounts).foreach(_.unpersist())
      step("job 11 export tables")
      val roleBase = concat(lit(s"$target/"), roleCol)
      def finish(df: DataFrame, windowed: Boolean): DataFrame =
        df.withColumn("exportRole", roleCol).withColumn("windowed", lit(windowed))
      val na = (df: DataFrame, why: String) => ExportLayout.notApplicable(df, why)
      val forR = (df: DataFrame, id: String, scope: String) =>
        ExportLayout.forResearcher(df, flags, id, scope)
      val forP = (df: DataFrame, a: String, b: String, scope: String) =>
        ExportLayout.forPair(df, flags, a, b, scope)
      final case class Spec(
          name: String,
          kind: String,
          key: Seq[String],
          windowed: Boolean,
          df: DataFrame,
          source: Option[DataFrame]
      )
      val baselineScope =
        "researcher_metrics row of the researcher in the baseline window of this mode (unwindowed fact)"
      val specs = Seq(
        Spec(
          "researcher",
          "node:RESEARCHER",
          Seq("researcherId"),
          false,
          forR(withBaseline(researcher), "researcherId", baselineScope),
          Some(researcher)
        ),
        Spec(
          "work",
          "node:WORK",
          Seq("workId"),
          false,
          withBaseline(work)
            .join(paperFlags, Seq("workId") ++ Parts, "left")
            .withColumn(
              "metricsFlagScope",
              lit("authors' researcher_metrics rows in the baseline window of this mode")
            ),
          Some(work)
        ),
        Spec(
          "venue",
          "node:VENUE",
          Seq("venueId"),
          false,
          na(withBaseline(perMode(in("venue"))), "venue rows hold no researcher"),
          Some(perMode(in("venue")))
        ),
        Spec(
          "topic",
          "node:TOPIC",
          Seq("topicId"),
          false,
          na(withBaseline(perMode(in("topic"))), "topic rows hold no researcher"),
          Some(perMode(in("topic")))
        ),
        Spec(
          "institution",
          "node:INSTITUTION",
          Seq("institutionId"),
          false,
          na(withBaseline(perMode(in("institution"))), "institution rows hold no researcher"),
          Some(perMode(in("institution")))
        ),
        Spec(
          "authored",
          "edge:AUTHORED",
          Seq("edgeId"),
          false,
          forR(withBaseline(authored), "researcherId", baselineScope),
          Some(authored)
        ),
        Spec(
          "coauthor_edge",
          "edge:COAUTHORED_WITH",
          Seq("edgeId"),
          true,
          forP(
            edges
              .withColumnRenamed("supportingWorksUri", "inputSupportingWorksUri")
              .withColumn(
                "supportingWorksUri",
                ExportLayout
                  .fragmentUri(roleBase, "coauthor_supporting_work", "edgeId", col("edgeId"))
              ),
            "lowResearcherId",
            "highResearcherId",
            "researcher_metrics rows of the two researchers in this mode and window (flagged when either is flagged)"
          ),
          Some(edges)
        ),
        Spec(
          "published_in",
          "edge:PUBLISHED_IN",
          Seq("edgeId"),
          false,
          na(withBaseline(perMode(in("published_in"))), "work-venue edge"),
          Some(perMode(in("published_in")))
        ),
        Spec(
          "has_topic",
          "edge:HAS_TOPIC",
          Seq("edgeId"),
          false,
          na(withBaseline(perMode(in("has_topic"))), "work-topic edge"),
          Some(perMode(in("has_topic")))
        ),
        Spec(
          "affiliated_with",
          "edge:AFFILIATED_WITH",
          Seq("edgeId"),
          false,
          forR(withBaseline(in("affiliated_with")), "researcherId", baselineScope),
          Some(in("affiliated_with"))
        ),
        Spec(
          "resolves_to",
          "lineage:RESOLVES_TO (mention to researcher; mentions are not exported as nodes)",
          Seq("mentionId"),
          false,
          forR(withBaseline(in("resolves_to")), "researcherId", baselineScope),
          Some(in("resolves_to"))
        ),
        Spec(
          "work_member",
          "lineage:source work to canonical work",
          Seq("workId"),
          false,
          na(withBaseline(perMode(in("work_member"))), "source work mapping"),
          Some(perMode(in("work_member")))
        ),
        Spec(
          "coauthor_supporting_work",
          "evidence:supporting works of COAUTHORED_WITH edges",
          Seq("edgeId", "workId"),
          true,
          forP(
            in("coauthor_supporting_work"),
            "lowResearcherId",
            "highResearcherId",
            "researcher_metrics rows of the edge's two researchers in this mode and window"
          ),
          Some(in("coauthor_supporting_work"))
        ),
        Spec(
          "researcher_metrics",
          "analytics:jobs 3, 4, 8 (flagged rows kept)",
          Seq("researcherId"),
          true,
          forR(
            metrics
              .withColumnRenamed("maximumTeamWorksUri", "inputMaximumTeamWorksUri")
              .withColumn(
                "maximumTeamWorksUri",
                when(col("inputMaximumTeamWorksUri").isNull, lit(null).cast(StringType))
                  .otherwise(
                    ExportLayout.fragmentUri(
                      roleBase,
                      "researcher_max_team_work",
                      "researcherId",
                      col("researcherId")
                    )
                  )
              ),
            "researcherId",
            "the row's own core-contract flags (flagged rows kept)"
          ),
          Some(metrics)
        ),
        Spec(
          "researcher_max_team_work",
          "analytics:full maximum-team work lists",
          Seq("researcherId", "workId"),
          true,
          forR(
            in("researcher_max_team_work"),
            "researcherId",
            "the researcher's researcher_metrics row"
          ),
          Some(in("researcher_max_team_work"))
        ),
        Spec(
          "component",
          "analytics:job 4 connected components",
          Seq("componentId"),
          true,
          ExportLayout.forGroup(
            component,
            rComp.select(Seq("researcherId", "componentId").map(col) ++ Parts.map(col)*),
            flags,
            Seq("componentId"),
            "component members"
          ),
          Some(component)
        ),
        Spec(
          "community",
          "analytics:job 6 communities (approximate; singletons are not groups)",
          Seq("communityId"),
          true,
          ExportLayout
            .forGroup(
              community,
              rComm.select(Seq("researcherId", "communityId").map(col) ++ Parts.map(col)*),
              flags,
              Seq("communityId"),
              "community members"
            )
            .withColumn("isMultiMemberGroup", col("communitySize") >= SummaryTables.MinGroupSize),
          Some(community)
        ),
        Spec(
          "researcher_community",
          "analytics:job 6 membership",
          Seq("researcherId"),
          true,
          forR(rComm, "researcherId", "the researcher's researcher_metrics row"),
          Some(rComm)
        ),
        Spec(
          "cross_community_edge",
          "analytics:job 6 coauthor edges between communities",
          Seq("edgeId"),
          true,
          forP(
            in("cross_community_edge"),
            "lowResearcherId",
            "highResearcherId",
            "the two researchers' researcher_metrics rows"
          ),
          Some(in("cross_community_edge"))
        ),
        Spec(
          "researcher_bridge",
          "analytics:job 7 bridges",
          Seq("researcherId"),
          true,
          forR(in("researcher_bridge"), "researcherId", "the researcher's researcher_metrics row"),
          Some(in("researcher_bridge"))
        ),
        Spec(
          "benchmark_pair",
          "evidence:job 5 benchmark pairs",
          Seq("pairId"),
          true,
          forP(
            in("benchmark_pair"),
            "source",
            "target",
            "the pair's two researchers' researcher_metrics rows"
          ),
          Some(in("benchmark_pair"))
        ),
        Spec(
          "path_hop",
          "evidence:job 5 path hops (COAUTHORED_WITH edges only)",
          Seq("pairId", "hopIndex"),
          true,
          forP(
            in("path_hop").withColumn(
              "supportingWorksUri",
              ExportLayout
                .fragmentUri(roleBase, "coauthor_supporting_work", "edgeId", col("edgeId"))
            ),
            "fromResearcherId",
            "toResearcherId",
            "the hop's two researchers' researcher_metrics rows"
          ),
          Some(in("path_hop"))
        ),
        Spec(
          "path_length_sample",
          "analytics:job 5 sampled distances",
          Seq("source", "dist"),
          true,
          forR(
            in("path_length_sample"),
            "source",
            "the sampled source researcher's researcher_metrics row"
          ),
          Some(in("path_length_sample"))
        ),
        Spec("window_profile", "analytics:job 9 per-window profile", Seq(), true, profileT, None),
        Spec(
          "window_comparison",
          "analytics:job 9 peer comparisons",
          Seq("kind", "compareWindowStart", "compareWindowEnd"),
          true,
          comparisonT,
          None
        ),
        Spec(
          "group_best_match",
          "analytics:job 9 best matches",
          Seq("kind", "groupId", "toWindowStart", "toWindowEnd"),
          true,
          bmT,
          None
        ),
        Spec(
          "window_baseline_share",
          "analytics:job 9 containment in the baseline",
          Seq(),
          true,
          written("window_baseline_share"),
          None
        ),
        Spec("researcher_summary", "summary:job 10", Seq("researcherId"), true, rsT, None),
        Spec(
          "community_summary",
          "summary:job 10 (multi-member communities only)",
          Seq("communityId"),
          true,
          csT,
          None
        ),
        Spec("paper_summary", "summary:job 10 (baseline window)", Seq("workId"), false, psT, None),
        Spec("topic_summary", "summary:job 10 (baseline window)", Seq("topicId"), false, tsT, None),
        Spec(
          "path_summary",
          "summary:job 10 (20 benchmark pairs per mode)",
          Seq("pairId"),
          true,
          pathT,
          None
        )
      )
      val exported = mutable.LinkedHashMap.empty[(Boolean, String), DataFrame]
      val exportEntries = mutable.ArrayBuffer.empty[(Boolean, ujson.Value)]
      for s <- specs do
        val df = ExportLayout.sortForExport(s.name, finish(s.df, s.windowed))
        for m <- modes do
          val role = ExportLayout.role(m)
          step(s"export $role/${s.name}")
          val uri = s"$exportUri/$role/${s.name}"
          val back = TableIO.writeAndReadBack(spark, df.where(col(ModeCol) === m), uri, Parts)
          val (n, st) = stats(uri, back)
          put(s"export.$role.${s.name}", st)
          provenanceFor(s"export/$role/${s.name}", uri, n)
          exported((m, s.name)) = back
          sm(m, s"job11.${s.name}.rows", n.toDouble)
          exportEntries += m -> ujson.Obj(
            "table" -> s.name,
            "kind" -> s.kind,
            "key" -> ujson.Arr.from((s.key ++ Parts).map(ujson.Str(_))),
            "windowed" -> s.windowed,
            "rows" -> num(n),
            "parquetFiles" -> st("parquetFiles"),
            "contentHashSum" -> st("contentHashSum"),
            "localUri" -> uri,
            "targetUri" -> s"$target/$role/${s.name}",
            "partitionColumns" -> ujson.Arr.from(Parts.map(ujson.Str(_))),
            "columns" -> ujson.Arr.from(
              back.schema.fields.toSeq.map(f => ujson.Str(s"${f.name}:${f.dataType.simpleString}"))
            )
          )
          record(
            "export-required-columns",
            s"$role/${s.name}",
            ExportLayout.missingRequired(back.columns.toSeq).size.toLong,
            true,
            "exported table lacks mode, window, exportRole, windowed or a metrics-flag column",
            ExportLayout.missingRequired(back.columns.toSeq)
          )
          check(
            "export-role-matches-mode",
            s"$role/${s.name}",
            back.where(col(ModeCol) =!= m || col("exportRole") =!= role),
            hard = true,
            "rows filed under the wrong role"
          )
          s.source.foreach { src =>
            val expected = src.where(col(ModeCol) === m).count()
            record(
              "export-rows-equal-input",
              s"$role/${s.name}",
              math.abs(n - expected),
              true,
              "|exported rows - input rows| for this mode (flag joins must not add or drop rows)",
              Seq(s"exported=$n input=$expected")
            )
          }
          if s.key.nonEmpty then
            check(
              "export-key-unique",
              s"$role/${s.name}",
              back.groupBy((s.key ++ Parts).map(col)*).count().where(col("count") > 1),
              hard = true,
              s"duplicate keys (${(s.key ++ Parts).mkString(", ")})"
            )

      step("job 11 export invariants")
      record(
        "no-possible-same-table-exported",
        "-",
        specs.count(_.name.contains("possible_same")).toLong,
        true,
        "possible_same is never exported (never an edge)"
      )
      val ps2 = in("possible_same")
        .select(
          least(col("lowResearcherId"), col("highResearcherId")).as("lowResearcherId"),
          greatest(col("lowResearcherId"), col("highResearcherId")).as("highResearcherId"),
          col(ModeCol)
        )
        .distinct()
      // Context for export-written-no-possible-same-edge: pairs that are both (real edges).
      ps2
        .join(
          edges.select("lowResearcherId", "highResearcherId", ModeCol).distinct(),
          Seq("lowResearcherId", "highResearcherId", ModeCol)
        )
        .groupBy(ModeCol)
        .count()
        .collect()
        .foreach(r =>
          put(s"job11.possibleSamePairsAlsoCoauthorPairs.${r.getBoolean(0)}", num(r.getLong(1)))
        )
      for m <- modes do
        val role = ExportLayout.role(m)
        def e(n: String) = exported((m, n))
        check(
          "export-edge-is-coauthor-edge",
          s"$role/coauthor_edge",
          ExportLayout.nonCoauthorEdges(e("coauthor_edge"), edges),
          hard = true,
          "exported COAUTHORED_WITH rows that are not Round 1 coauthor edges of the mode and window"
        )
        check(
          "no-possible-same-edge",
          s"$role/coauthor_edge",
          ExportLayout.possibleSameAsEdges(e("coauthor_edge"), edges, ps2),
          hard = true,
          "exported edges that are possible-same links and not coauthor edges"
        )
        for (t, a, b) <- Seq(
            ("path_hop", "fromResearcherId", "toResearcherId"),
            ("cross_community_edge", "lowResearcherId", "highResearcherId")
          )
        do
          check(
            "no-possible-same-edge",
            s"$role/$t",
            ExportLayout.nonCoauthorEdges(
              e(t).select(
                least(col(a), col(b)).as("lowResearcherId"),
                greatest(col(a), col(b)).as("highResearcherId"),
                col("edgeId"),
                col(ModeCol),
                col("windowStart"),
                col("windowEnd")
              ),
              edges
            ),
            hard = true,
            s"$t rows whose edgeId is not a coauthor edge of the mode and window"
          )
        def dangling(
            name: String,
            t: String,
            c: String,
            node: String,
            nc: String,
            windowed: Boolean
        ): Unit =
          val keys = if windowed then Seq(ModeCol, "windowStart", "windowEnd") else Seq(ModeCol)
          check(
            "export-no-dangling-reference",
            s"$role/$name",
            e(t)
              .select((col(c).as("__ref") +: keys.map(col))*)
              .where(col("__ref").isNotNull)
              .join(
                e(node).select((col(nc).as("__ref") +: keys.map(col))*),
                Seq("__ref") ++ keys,
                "left_anti"
              ),
            hard = true,
            s"$t.$c values missing from exported $node.$nc"
          )
        dangling(
          "authored.researcherId",
          "authored",
          "researcherId",
          "researcher",
          "researcherId",
          false
        )
        dangling("authored.workId", "authored", "workId", "work", "workId", false)
        dangling(
          "coauthor_edge.low",
          "coauthor_edge",
          "lowResearcherId",
          "researcher",
          "researcherId",
          false
        )
        dangling(
          "coauthor_edge.high",
          "coauthor_edge",
          "highResearcherId",
          "researcher",
          "researcherId",
          false
        )
        dangling("published_in.workId", "published_in", "workId", "work", "workId", false)
        dangling("published_in.venueId", "published_in", "venueId", "venue", "venueId", false)
        dangling("has_topic.workId", "has_topic", "workId", "work", "workId", false)
        dangling("has_topic.topicId", "has_topic", "topicId", "topic", "topicId", false)
        dangling(
          "affiliated_with.researcherId",
          "affiliated_with",
          "researcherId",
          "researcher",
          "researcherId",
          false
        )
        dangling(
          "affiliated_with.institutionId",
          "affiliated_with",
          "institutionId",
          "institution",
          "institutionId",
          false
        )
        dangling(
          "resolves_to.researcherId",
          "resolves_to",
          "researcherId",
          "researcher",
          "researcherId",
          false
        )
        dangling(
          "researcher_metrics.researcherId",
          "researcher_metrics",
          "researcherId",
          "researcher",
          "researcherId",
          false
        )
        dangling(
          "coauthor_supporting_work.edgeId",
          "coauthor_supporting_work",
          "edgeId",
          "coauthor_edge",
          "edgeId",
          true
        )
        dangling(
          "coauthor_supporting_work.workId",
          "coauthor_supporting_work",
          "workId",
          "work",
          "workId",
          false
        )
        dangling("path_hop.edgeId", "path_hop", "edgeId", "coauthor_edge", "edgeId", true)
        dangling(
          "researcher_summary.researcherId",
          "researcher_summary",
          "researcherId",
          "researcher",
          "researcherId",
          false
        )
        dangling("paper_summary.workId", "paper_summary", "workId", "work", "workId", false)
        check(
          "export-uri-scheme",
          role,
          e("coauthor_edge")
            .select(col("supportingWorksUri").as("u"), col("edgeId"))
            .unionByName(e("path_hop").select(col("supportingWorksUri").as("u"), col("edgeId")))
            .where(
              !col("u").startsWith(s"$target/$role/coauthor_supporting_work/") || !col("u")
                .endsWith(concat(lit("#edgeId="), col("edgeId")))
            )
            .unionByName(
              e("researcher_metrics")
                .where(
                  col("maximumTeamWorksUri").isNotNull && !col("maximumTeamWorksUri")
                    .startsWith(s"$target/$role/researcher_max_team_work/")
                )
                .select(col("maximumTeamWorksUri").as("u"), col("researcherId").as("edgeId"))
            ),
          hard = true,
          s"exported URIs not under the export target $target/$role with the row's own fragment"
        )
        record(
          "export-flagged-rows-kept",
          role,
          math.abs(
            e("researcher_metrics")
              .where(col("coreContractViolation"))
              .count() - metrics.where(col(ModeCol) === m && col("coreContractViolation")).count()
          ),
          true,
          "flagged researcher_metrics rows are exported (not dropped)"
        )
        // Round 5a: fragment count rules (core GraphEdge.CoauthorKeys and
        // ResearcherMetrics.maximumTeamWorksUri) and unwindowed edge identity.
        check(
          "export-supporting-work-count",
          s"$role/coauthor_edge",
          ExportChecks
            .supportingWorkCountMismatch(e("coauthor_edge"), e("coauthor_supporting_work")),
          hard = true,
          "edges whose coauthor_supporting_work rows (same edgeId, mode and window) do not number jointPublicationCount, or supporting rows without an edge"
        )
        check(
          "export-maximum-team-count",
          s"$role/researcher_metrics",
          ExportChecks
            .maximumTeamCountMismatch(e("researcher_metrics"), e("researcher_max_team_work")),
          hard = true,
          "metrics rows whose researcher_max_team_work rows (same researcherId, mode and window) do not number maximumTeamWorkCount, or list rows without a metrics row"
        )
        // Round 5b (M6): a real check on the files as written, re-read from disk by path.
        for (t, a, b) <- ExportChecks.WrittenEdgeTables do
          // R2: no re-read row may have a null end or edge ID, or the possible-same check below
          // could pass on nulls (missing or renamed columns). The row-count half compares two
          // reads of the same written files (exportedRows counts the read-back stored above), so
          // it is not an independent count; export-rows-equal-input gives row non-vacuity.
          val rb = ExportChecks.writtenEdgeReadback(spark, s"$exportUri/$role/$t", a, b)
          val exportedRows = e(t).count()
          record(
            "export-written-edge-readable",
            s"$role/$t",
            rb.nullRows + math.abs(rb.rows - exportedRows),
            true,
            s"written $t files re-read by path: rows with a null $a, $b or edgeId, plus |re-read rows - exported rows|",
            Seq(s"reRead=${rb.rows} exported=$exportedRows nullRows=${rb.nullRows}")
          )
          check(
            "export-written-no-possible-same-edge",
            s"$role/$t",
            ExportChecks.writtenPossibleSameEdges(spark, s"$exportUri/$role/$t", a, b, ps2, edges),
            hard = true,
            s"rows of the written $t Parquet files (re-read by path) whose pair is a possible-same pair and that are not an input coauthor edge of the same mode and window"
          )
        for (t, et, from, to) <- ExportChecks.UnwindowedEdges do
          check(
            "export-unwindowed-edge-id",
            s"$role/$t",
            ExportChecks.unwindowedEdgeIdMismatch(e(t), et, from, to),
            hard = true,
            s"windowed=false $t rows whose edgeId is not core StableIds.graphEdgeId(${et.wire}, $from, $to, window None, policyVersion None)"
          )
      record(
        "export-bucket-configured",
        "-",
        if cfg.exportBucket == "CHANGE_ME" then 1L else 0L,
        false,
        "the export bucket is a placeholder (CHANGE_ME); a real bucket must be supplied before upload (no upload is done by this job)",
        Seq(target)
      )

      step("job 11 export manifest")
      val checkedFiles = Seq(
        "modules/storage/src/main/scala/.gitkeep (storage module holds no source: no loader, adapter or format)",
        "modules/storage/src/test/scala/.gitkeep",
        "modules/core/src/main/scala/scholarchain/core/model/Graph.scala (GraphNode/GraphEdge JSON record contracts; no bulk-load file format)",
        "modules/core/src/main/scala/scholarchain/core/model/Enums.scala (NodeType/EdgeType wire names, documented as Neptune labels)",
        "modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala (edge ID is the idempotent upsert key for Neptune and DynamoDB)",
        "modules/core/src/main/resources/reference.conf and core/config/ConfigKeys.scala (storage.curated-bucket, neptune-endpoint, dynamodb-table, vector-bucket, vector-index: placeholders only)",
        "modules/core/src/main/scala/scholarchain/core/model/Rag.scala (EvidenceItem, EvidenceBundle; no vector record or embedding contract)"
      )
      def tablesOf(m: Boolean) = ujson.Arr.from(exportEntries.filter(_._1 == m).map(_._2))
      val blocked = (target: String, needs: Seq[String], candidates: Seq[String]) =>
        ujson.Obj(
          "status" -> "BLOCKED-ON storage-engineer",
          "reason" -> s"no $target load format or adapter contract is defined in modules/storage or modules/core; spark-engineer does not invent one",
          "storageEngineerMustDefine" -> ujson.Arr.from(needs.map(ujson.Str(_))),
          "candidateExportTables" -> ujson.Arr.from(candidates.map(ujson.Str(_))),
          "filesChecked" -> ujson.Arr.from(checkedFiles.map(ujson.Str(_)))
        )
      val loaders0 = ujson.Obj(
        "neptune" -> blocked(
          "Neptune",
          Seq(
            "bulk-load file format (Gremlin CSV ~id/~label/~from/~to or openCypher CSV) and the column-to-property mapping",
            "which export tables become vertices and edges, and how windowed COAUTHORED_WITH edges are represented; the two roles are loaded as primary only or into separate graphs (loaderRules)",
            "how supportingWorksUri and the metrics-flag columns are stored as properties",
            "whether AUTHOR_MENTION vertices are loaded (resolves_to is exported as lineage only)"
          ),
          Seq(
            "researcher",
            "work",
            "venue",
            "topic",
            "institution",
            "authored",
            "coauthor_edge",
            "published_in",
            "has_topic",
            "affiliated_with",
            "resolves_to"
          )
        ),
        "dynamodb" -> blocked(
          "DynamoDB",
          Seq(
            "table key design (partition and sort keys) and item attribute names",
            "which records are stored (researcher profiles, metrics, summaries, path evidence)",
            "item size limits for list attributes (facts, mentionIds)"
          ),
          Seq(
            "researcher_metrics",
            "researcher_summary",
            "community_summary",
            "paper_summary",
            "topic_summary",
            "path_summary",
            "benchmark_pair",
            "path_hop"
          )
        ),
        "s3Vectors" -> blocked(
          "S3 Vectors",
          Seq(
            "embedding model and dimension (rag.embedding-model-id is CHANGE_ME)",
            "vector key and metadata keys",
            "which text is embedded (the job 10 summary column is the candidate)",
            "chunking rules and the chunkId mapping (core StableIds.chunkId)"
          ),
          Seq(
            "researcher_summary",
            "community_summary",
            "paper_summary",
            "topic_summary",
            "path_summary"
          )
        ),
        "s3" -> ujson.Obj(
          "status" -> "GENERIC PARQUET EXPORT ONLY; adapter BLOCKED-ON storage-engineer",
          "reason" -> "the Parquet export below is ready to copy unchanged; no S3 adapter, key layout or curated-bucket prefix convention is defined in modules/storage or modules/core, so the target prefix is a spark-engineer placeholder (--export-bucket, --export-prefix)",
          "storageEngineerMustDefine" -> ujson.Arr(
            "curated-bucket key layout for graph exports, or acceptance of <prefix>/<role>/<table>/<partitions>",
            "whether both roles are uploaded or only primary-refined"
          ),
          "filesChecked" -> ujson.Arr.from(checkedFiles.map(ujson.Str(_)))
        )
      )
      val uriConvention = ExportLayout.UriConvention
      val loaderRules = ExportLayout.LoaderRules
      // Every load manifest carries the loader rules and the URI convention (finding M4).
      val loaders = ujson.Obj.from(
        loaders0.obj.toSeq.map((n, v) =>
          n -> ujson.Obj.from(
            v.obj.toSeq ++ Seq("loaderRules" -> loaderRules, "uriConvention" -> uriConvention)
          )
        )
      )
      val exportManifest = ujson.Obj(
        "stage" -> Stage,
        "runId" -> runProvenance.runId.value,
        "configHash" -> cfg.configHash,
        "gitCommit" -> cfg.gitCommit,
        "gitDirty" -> cfg.gitDirty,
        "localExportUri" -> exportUri,
        "targetUri" -> target,
        "uploaded" -> false,
        "awsCalls" -> "none",
        "layout" -> "<root>/<role>/<table>/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>/part-*.parquet, plus _provenance.json per <role>/<table>",
        "requiredColumns" -> ujson.Arr.from(ExportLayout.RequiredColumns.map(ujson.Str(_))),
        "unwindowedFacts" -> s"tables with windowed=false are filed under the baseline window $bs-$be; that window is a filing location, not a time filter",
        "primary" -> ujson.Obj(
          "role" -> "primary-refined",
          "includeProbabilisticMerges" -> false,
          "tables" -> tablesOf(false)
        ),
        "secondary" -> ujson.Obj(
          "role" -> "secondary-full",
          "includeProbabilisticMerges" -> true,
          "label" -> "full Phase 5 clusters including probabilistic merges; secondary, for comparison only",
          "tables" -> tablesOf(true)
        ),
        "excluded" -> ujson.Arr(
          ujson.Obj(
            "table" -> "possible_same",
            "reason" -> "accepted cross-cluster pairs that were not merged; never merged and never an edge, so never exported"
          ),
          ujson.Obj(
            "table" -> "accepted_link",
            "reason" -> "entity-resolution decisions, not graph content"
          ),
          ujson.Obj(
            "table" -> "coauthor_pair_work",
            "reason" -> "unwindowed pair-work list; the windowed coauthor_edge and coauthor_supporting_work are exported instead"
          ),
          ujson.Obj(
            "table" -> "*_quarantine",
            "reason" -> "all Round 1 quarantine tables have 0 rows"
          ),
          ujson.Obj(
            "table" -> "researcher_component, researcher_coreness, work_team_size",
            "reason" -> "their columns are already in researcher_metrics and work"
          )
        ),
        "loaderRules" -> loaderRules,
        "loaders" -> loaders,
        "supportingWorksUriConvention" -> uriConvention
      )
      writeText(s"$exportUri/export-manifest.json", ujson.write(exportManifest, indent = 2) + "\n")
      for (n, v) <- loaders.obj do
        writeText(s"$exportUri/load-manifests/$n.json", ujson.write(v, indent = 2) + "\n")
      put("job11.loaders", ujson.Obj.from(loaders.obj.toSeq.map((n, v) => n -> v("status"))))
      Seq(flags, metrics).foreach(_.unpersist())

    // ---- Delta and manifest ----------------------------------------------------------------------
    val delta = ujson.Arr.from(
      summary.keys.collect { case ("false", k) => k }.toSeq.distinct.flatMap { k =>
        for
          f <- summary.get(("false", k))
          t <- summary.get(("true", k))
        yield ujson
          .Obj("measure" -> k, "false" -> dbl(f), "true" -> dbl(t), "trueMinusFalse" -> dbl(t - f))
      }
    )
    step("provenance audit")
    val (audits, recountTotal) = ProvenanceCounts.audit(
      spark,
      ledger,
      inputUris,
      sidecarsWritten.toSeq,
      u => String(readBytes(u), StandardCharsets.UTF_8)
    )
    audits.foreach(a =>
      record(a.name, "-", a.violations, true, a.description, a.examples.take(cfg.exampleLimit))
    )
    put("provenance.inputRecordCountRecount", num(recountTotal))
    step("manifest")
    val hardFailures = invariants.filter(i => i.hard && !i.passed)
    val (guards, checks) = invariants.partition(i => ConstructionGuards.isGuard(i.name, i.scope))
    val stages = stageMetrics.stages
    writeText(
      s"${cfg.outputUri}/stage-metrics.tsv",
      (StageMetricsListener.Header +: stages.map(StageMetricsListener.tsv)).mkString("\n") + "\n"
    )
    writeText(
      s"${cfg.outputUri}/physical-plans.txt",
      planListener.all.map((d, p) => s"===== $d\n$p\n").mkString("\n")
    )
    val manifestJson = ujson.Obj(
      "stage" -> Stage,
      "status" -> (if hardFailures.isEmpty then "COMPLETE" else "FAILED"),
      "startedAt" -> started.toString,
      "finishedAt" -> Instant.now().toString,
      "runId" -> runProvenance.runId.value,
      "configHash" -> cfg.configHash,
      "params" -> ujson.Obj.from(cfg.params.toSeq.sortBy(_._1).map((k, v) => k -> ujson.Str(v))),
      "gitCommit" -> cfg.gitCommit,
      "gitDirty" -> cfg.gitDirty,
      "round1" -> ujson.Obj(
        "uri" -> cfg.round1Uri,
        "runId" -> cfg.round1RunId,
        "manifestSha256" -> cfg.round1ManifestSha256
      ),
      "round2Flagged" -> ujson.Obj(
        "uri" -> cfg.round2Uri,
        "runId" -> cfg.round2RunId,
        "manifestSha256" -> cfg.round2ManifestSha256
      ),
      "round3" -> ujson.Obj(
        "uri" -> cfg.round3Uri,
        "runId" -> cfg.round3RunId,
        "manifestSha256" -> cfg.round3ManifestSha256
      ),
      "sourceRecords" -> ujson.Obj(
        "erRunUri" -> r1Inputs("erRunUri"),
        "erRunId" -> r1Inputs("erRunId"),
        "hadoopExportUri" -> r1Inputs("hadoopExportUri"),
        "hadoopExportRunId" -> r1Inputs("hadoopExportRunId"),
        "note" -> "read through the Round 1 tables built from them (names, titles, venues, topics, institutions); not reread"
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
      "windows" -> ujson.Obj(
        "comparable" -> ujson.Arr.from(cfg.comparableWindows.map(w => ujson.Str(windowLabel(w)))),
        "baseline" -> windowLabel(cfg.baselineWindow),
        "peerPairs" -> ujson.Arr.from(
          Round4Config
            .peerPairs(cfg.comparableWindows)
            .map((a, b) => ujson.Str(s"${windowLabel(a)} vs ${windowLabel(b)}"))
        ),
        "rule" -> "only comparable windows are compared with each other; the baseline contains them and appears only in window_profile (role baseline) and window_baseline_share (containment)"
      ),
      "edgeRule" -> "only coauthor_edge rows are edges; possible_same is read only to prove that no exported edge is a possible-same link and is never exported",
      "flaggedRows" -> "core-contract-flagged researcher_metrics rows are included in every Round 4 output; every exported table carries coreContractViolation, brokenRules, flaggedResearcherCount and metricsFlagScope",
      "communityCaveat" -> "communities come from modified synchronous label propagation (self vote = max incident weight): no general convergence guarantee, counts are approximate and algorithm-dependent; singleton communities exceed singleton components because a degree-1 node can keep its own label; singletons are never presented as groups",
      "counts" -> ujson.Obj.from(counts.toSeq),
      "deltaTrueMinusFalse" -> delta,
      "invariants" -> ujson.Arr.from(
        checks.map(i =>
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
        guards.map(i =>
          ujson.Obj(
            "name" -> i.name,
            "scope" -> i.scope,
            "kind" -> "construction-guard",
            "violations" -> num(i.violations),
            "result" -> (if i.passed then "PASS" else "FAIL"),
            "whyItCannotFail" -> ConstructionGuards.reason(i.name),
            "description" -> i.description,
            "examples" -> ujson.Arr.from(i.examples.map(ujson.Str(_)))
          )
        )
      ),
      "invariantTotals" -> ujson.Obj(
        "hardPass" -> num(checks.count(i => i.hard && i.passed).toLong),
        "hardFail" -> num(checks.count(i => i.hard && !i.passed).toLong),
        "softPass" -> num(checks.count(i => !i.hard && i.passed).toLong),
        "softFail" -> num(checks.count(i => !i.hard && !i.passed).toLong),
        "constructionGuardPass" -> num(guards.count(_.passed).toLong),
        "constructionGuardFail" -> num(guards.count(!_.passed).toLong),
        "note" -> "construction guards are not counted as hard invariants; a failing guard still fails the run"
      ),
      "joinAndExchangeOperators" -> ujson.Obj.from(
        planListener.operatorCounts.map((k, v) => k -> num(v.toLong))
      ),
      "longestStageMs" -> num(stages.map(_.durationMs).maxOption.getOrElse(0L)),
      "totalShuffleReadBytes" -> num(stages.map(_.shuffleReadBytes).sum),
      "totalShuffleWriteBytes" -> num(stages.map(_.shuffleWriteBytes).sum)
    )
    writeText(s"${cfg.outputUri}/run-manifest.json", ujson.write(manifestJson, indent = 2) + "\n")
    println(
      s"PHASE6R4 manifest written: ${cfg.outputUri}/run-manifest.json status=${manifestJson("status").str}"
    )
    hardFailures.foreach(i =>
      System.err.println(
        s"PHASE6R4 HARD INVARIANT FAILED: ${i.name} [${i.scope}] violations=${i.violations}"
      )
    )
    hardFailures.isEmpty
