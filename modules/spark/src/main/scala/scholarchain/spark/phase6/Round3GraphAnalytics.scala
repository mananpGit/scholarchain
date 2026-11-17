package scholarchain.spark.phase6

import org.apache.hadoop.fs.Path as HPath
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.storage.StorageLevel
import scholarchain.core.model.Provenance
import scholarchain.core.wire.Wire

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import scala.collection.mutable
import scala.util.chaining.scalaUtilChainingOps
import scala.jdk.CollectionConverters.*

/** Phase 6 Round 3 runner: job 6 (communities), job 7 (bridges), job 5 (paths), per
  * `includeProbabilisticMerges` mode and Round 1 window.
  *
  * Graph = `coauthor_edge` rows only; possible-same links are never edges. Every component
  * reference is keyed on (includeProbabilisticMerges, window, componentId): the first two are
  * partition columns of every table and every join below is restricted to one mode and window.
  */
object Round3GraphAnalytics:
  val Stage = "phase06-round3-graph-analytics"

  final case class Invariant(
      name: String,
      scope: String,
      violations: Long,
      hard: Boolean,
      description: String,
      examples: Seq[String]
  ):
    def passed: Boolean = violations == 0

  private def f(n: String, t: DataType) = StructField(n, t, nullable = true)
  private val Parts = Seq(
    f("includeProbabilisticMerges", BooleanType),
    f("windowStart", IntegerType),
    f("windowEnd", IntegerType)
  )
  private val PartNames = Parts.map(_.name).toSet
  val ResearcherComponentSchema: StructType =
    StructType(
      Seq(
        f("researcherId", StringType),
        f("componentId", StringType),
        f("componentSize", LongType)
      ) ++ Parts
    )
  val ComponentSchema: StructType =
    StructType(
      Seq(
        f("componentId", StringType),
        f("componentSize", LongType),
        f("edgeCount", LongType)
      ) ++ Parts
    )
  val EdgeSchema: StructType = StructType(
    Seq(
      f("lowResearcherId", StringType),
      f("highResearcherId", StringType),
      f("weight", DoubleType),
      f("edgeId", StringType)
    ) ++ Parts
  )
  val SupportingSchema: StructType = StructType(
    Seq(
      f("lowResearcherId", StringType),
      f("highResearcherId", StringType),
      f("workId", StringType),
      f("year", IntegerType),
      f("edgeId", StringType)
    ) ++ Parts
  )
  val PossibleSameSchema: StructType = StructType(
    Seq(
      f("lowResearcherId", StringType),
      f("highResearcherId", StringType),
      f("matchPath", StringType),
      f("reason", StringType),
      f("includeProbabilisticMerges", BooleanType)
    )
  )

  def main(args: Array[String]): Unit =
    val cfg =
      Round3Config.parse(args.toSeq).fold(e => { System.err.println(e); sys.exit(2) }, identity)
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

  def run(spark: SparkSession, cfg: Round3Config): Boolean =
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
      println(s"PHASE6R3 ${Instant.now()} step: $name")
    def num(l: Long): ujson.Value = ujson.Num(l.toDouble)
    def dbl(d: Double): ujson.Value = if d.isNaN || d.isInfinite then ujson.Null else ujson.Num(d)
    val counts = mutable.LinkedHashMap.empty[String, ujson.Value]
    def put(k: String, v: ujson.Value): Unit =
      counts(k) = v
      println(s"PHASE6R3 count $k = ${ujson.write(v)}")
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
        s"PHASE6R3 invariant $name [$scope] violations=$n ${if n == 0 then "PASS" else "FAIL"}"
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
      val it = p.getFileSystem(conf).listFiles(p, true)
      var n = 0L
      while it.hasNext do if it.next().getPath.getName.endsWith(".parquet") then n += 1
      n
    def sha256(b: Array[Byte]) =
      MessageDigest.getInstance("SHA-256").digest(b).map(x => f"${x & 0xff}%02x").mkString

    // ---- Input identity ---------------------------------------------------------------------------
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
    record(
      "round2-references-round1",
      "-",
      if m2("round1")("runId").str == cfg.round1RunId && m2("round1")(
          "manifestSha256"
        ).str == cfg.round1ManifestSha256
      then 0
      else 1,
      true,
      "the round-2-flagged manifest names the same Round 1 run and manifest SHA-256"
    )
    val windows =
      m1("windows").arr.map(w => (w("startYear").num.toInt, w("endYear").num.toInt)).toSeq
    val pathWindowKnown = windows.contains(cfg.pathWindow)
    record(
      "path-window-is-a-round1-window",
      "-",
      if pathWindowKnown then 0 else 1,
      true,
      "the path window is one of the Round 1 windows"
    )
    val identityOk = invariants.forall(_.passed)

    // Every input read is recorded in the run's input ledger (findings M3, R3, R4, R6).
    def read(
        label: String,
        base: String,
        manifestCounts: ujson.Value,
        table: String,
        schema: StructType
    ): DataFrame =
      val uri = s"$base/tables/$table"
      ledger.read(uri, InputKind.Parquet)
      val fileSchema = spark.read.parquet(uri).schema
      val missing = schema.fields
        .filterNot(x => PartNames(x.name))
        .filterNot(x => fileSchema.fields.exists(g => g.name == x.name && g.dataType == x.dataType))
      record(
        s"$label-schema.$table",
        "-",
        missing.length.toLong,
        true,
        s"columns of $label $table missing or of another type",
        missing.map(_.toString).toSeq
      )
      val df = spark.read.schema(schema).parquet(uri)
      val n = df.count()
      ledger.checkedCount(uri, n)
      val expected = rowsOf(manifestCounts(s"table.$table")("rows"))
      record(
        s"$label-rows.$table",
        "-",
        math.abs(n - expected),
        true,
        s"|rows of $label $table - its manifest count|",
        Seq(s"read=$n manifest=$expected")
      )
      df
    step("input tables")
    val rcAll = if identityOk then
      read(
        "round2-flagged",
        cfg.round2Uri,
        m2("counts"),
        "researcher_component",
        ResearcherComponentSchema
      )
    else null
    val compAll = if identityOk then
      read("round2-flagged", cfg.round2Uri, m2("counts"), "component", ComponentSchema)
    else null
    val edgeAll = if identityOk then
      read("round1", cfg.round1Uri, m1("counts"), "coauthor_edge", EdgeSchema)
    else null
    val supAll = if identityOk then
      read("round1", cfg.round1Uri, m1("counts"), "coauthor_supporting_work", SupportingSchema)
    else null
    val psAll = if identityOk then
      read("round1", cfg.round1Uri, m1("counts"), "possible_same", PossibleSameSchema)
    else null
    val inputsOk = invariants.forall(_.passed)

    val r1Inputs = m1("inputs")
    val inputUris = Seq(
      s"${cfg.round1Uri}/run-manifest.json",
      s"${cfg.round2Uri}/run-manifest.json",
      s"${cfg.round2Uri}/tables/researcher_component",
      s"${cfg.round2Uri}/tables/component",
      s"${cfg.round1Uri}/tables/coauthor_edge",
      s"${cfg.round1Uri}/tables/coauthor_supporting_work",
      s"${cfg.round1Uri}/tables/possible_same"
    )
    // Run-level rule (finding R3); the end-of-run audit compares it with a recount (R4).
    val inputRecordCount =
      ProvenanceCounts.inputRecordCount(inputUris, ledger.checkedCounts).getOrElse(0L)
    val runProvenance = Provenance
      .create(
        r1Inputs("datasetId").str,
        Some(r1Inputs("manifestVersion").str),
        Some(r1Inputs("manifestChecksum").str),
        cfg.configHash,
        Stage,
        cfg.gitCommit,
        inputUris,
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
      val back = TableIO.writeAndReadBack(spark, df, uri, Parts.map(_.name))
      val n = back.count()
      val hash = back
        .select(
          sum(xxhash64(back.columns.toSeq.filterNot(PartNames).map(col)*).cast("decimal(38,0)"))
        )
        .head()
        .get(0)
      put(
        s"table.$name",
        ujson.Obj(
          "rows" -> num(n),
          "parquetFiles" -> num(listParquet(uri)),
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
          inputUris,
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

    def quantiles(df: DataFrame, c: String): ujson.Value =
      val r = df
        .agg(
          min(col(c)).cast("double"),
          expr(s"percentile($c, 0.5)"),
          expr(s"percentile($c, 0.95)"),
          max(col(c)).cast("double")
        )
        .head()
      ujson.Arr.from(
        (0 until 4).map(i =>
          Option(r.get(i)).fold(ujson.Null: ujson.Value)(v =>
            ujson.Num(v.asInstanceOf[Number].doubleValue)
          )
        )
      )

    val summary =
      mutable.LinkedHashMap.empty[(String, String), mutable.LinkedHashMap[String, Double]]
    val iterationLog = mutable.ArrayBuffer.empty[ujson.Value]

    if inputsOk then
      for includeProb <- cfg.includeProbabilisticMerges do
        val mode = includeProb.toString
        val perWindow = mutable.ArrayBuffer.empty[Seq[DataFrame]]
        // possible_same is mention-ordered; put its researcher ends in canonical order.
        val psMode = psAll
          .where(col("includeProbabilisticMerges") === includeProb)
          .select(
            least(col("lowResearcherId"), col("highResearcherId")).as("lowResearcherId"),
            greatest(col("lowResearcherId"), col("highResearcherId")).as("highResearcherId")
          )
          .distinct()
        for (ws, we) <- windows do
          val scope = s"$mode/$ws-$we"
          val wkey = s"$ws-$we"
          val sm = summary.getOrElseUpdate((mode, wkey), mutable.LinkedHashMap.empty)
          def inScope(df: DataFrame) =
            df.where(
              col("includeProbabilisticMerges") === includeProb && col("windowStart") === ws && col(
                "windowEnd"
              ) === we
            )
          def tag(df: DataFrame, algorithm: String, parameters: String) =
            df.withColumn("algorithm", lit(algorithm))
              .withColumn("parameters", lit(parameters))
              .withColumn("includeProbabilisticMerges", lit(includeProb))
              .withColumn("windowStart", lit(ws))
              .withColumn("windowEnd", lit(we))
          step(s"[$scope] graph")
          val nodes = inScope(rcAll)
            .select(col("researcherId").as("id"), col("componentId"))
            .persist(StorageLevel.MEMORY_AND_DISK)
          val edges = inScope(edgeAll)
            .select(
              col("lowResearcherId").as("src"),
              col("highResearcherId").as("dst"),
              col("weight"),
              col("edgeId")
            )
            .persist(StorageLevel.MEMORY_AND_DISK)
          val nodeCount = nodes.count()
          val edgeCount = edges.count()
          put(s"[$scope] graph", ujson.Obj("nodes" -> num(nodeCount), "edges" -> num(edgeCount)))
          check(
            "edge-inside-one-component",
            scope,
            edges
              .join(
                nodes.select(col("id").as("src"), col("componentId").as("c1")),
                Seq("src"),
                "left"
              )
              .join(
                nodes.select(col("id").as("dst"), col("componentId").as("c2")),
                Seq("dst"),
                "left"
              )
              .where(col("c1").isNull || col("c2").isNull || col("c1") =!= col("c2")),
            hard = true,
            "coauthor edges whose ends are missing from researcher_component or lie in two components of this mode and window"
          )

          // ---- Job 6 ----
          step(s"[$scope] job 6 communities")
          val lpa = Communities.run(
            nodes.select("id"),
            edges.select("src", "dst", "weight"),
            cfg.lpaSelfWeight,
            cfg.lpaMaxIterations,
            cfg.checkpointEvery,
            (i, c) => println(s"PHASE6R3 [$scope] lpa iteration $i changed=$c")
          )
          val members = lpa.communities.join(nodes, Seq("id")).persist(StorageLevel.MEMORY_AND_DISK)
          record(
            "communities-converged",
            scope,
            if lpa.converged then 0 else 1,
            false,
            s"label propagation converged within ${cfg.lpaMaxIterations} iterations (if not, the last state is kept)",
            Seq(s"iterations=${lpa.iterations} lastChanges=${lpa.changes.lastOption.getOrElse(0L)}")
          )
          check(
            "community-inside-one-component",
            scope,
            members
              .groupBy("communityId")
              .agg(countDistinct("componentId").as("n"))
              .where(col("n") > 1),
            hard = true,
            "communities spanning two components"
          )
          val labelled = edges
            .join(
              members.select(col("id").as("src"), col("communityId").as("srcCommunityId")),
              "src"
            )
            .join(
              members.select(col("id").as("dst"), col("communityId").as("dstCommunityId")),
              "dst"
            )
            .join(nodes.select(col("id").as("src"), col("componentId")), "src")
            .persist(StorageLevel.MEMORY_AND_DISK)
          val crossEdges = labelled.where(col("srcCommunityId") =!= col("dstCommunityId"))
          val communityTable = members
            .groupBy("communityId", "componentId")
            .agg(count(lit(1)).as("communitySize"))
            .join(
              labelled
                .where(col("srcCommunityId") === col("dstCommunityId"))
                .groupBy(col("srcCommunityId").as("communityId"))
                .agg(count(lit(1)).as("internalEdgeCount")),
              Seq("communityId"),
              "left"
            )
            .withColumn("internalEdgeCount", coalesce(col("internalEdgeCount"), lit(0L)))
            .persist(StorageLevel.MEMORY_AND_DISK)
          val communityCount = communityTable.count()
          val crossCount = crossEdges.count()
          put(
            s"[$scope] communities",
            ujson.Obj(
              "communities" -> num(communityCount),
              "singletonCommunities" -> num(
                communityTable.where(col("communitySize") === 1).count()
              ),
              "sizeMinMedianP95Max" -> quantiles(communityTable, "communitySize"),
              "sizeBuckets" -> ujson.Obj.from(
                communityTable
                  .groupBy(RefinedClustering.bucketOf(col("communitySize")).as("b"))
                  .count()
                  .collect()
                  .sortBy(r => RefinedClustering.Buckets.indexWhere(_._1 == r.getString(0)))
                  .map(r => r.getString(0) -> num(r.getLong(1)))
              ),
              "crossCommunityEdges" -> num(crossCount),
              "crossCommunityEdgeFraction" -> dbl(if edgeCount == 0 then 0.0
              else crossCount.toDouble / edgeCount),
              "iterations" -> num(lpa.iterations.toLong),
              "converged" -> ujson.Bool(lpa.converged),
              "changesPerIteration" -> ujson.Arr.from(lpa.changes.map(num))
            )
          )
          val largestCommunity = communityTable.agg(max("communitySize")).head().getLong(0)
          sm ++= Seq(
            "communities" -> communityCount.toDouble,
            "largestCommunity" -> largestCommunity.toDouble,
            "crossCommunityEdges" -> crossCount.toDouble,
            "lpaIterations" -> lpa.iterations.toDouble
          )

          // ---- Job 7 ----
          step(s"[$scope] job 7 bridges")
          val bridges = Bridges
            .select(
              Bridges.measures(members.select("id", "communityId"), edges.select("src", "dst")),
              cfg.bridgeMinDegree,
              cfg.bridgeTopK
            )
            .join(nodes, Seq("id"))
            .persist(StorageLevel.MEMORY_AND_DISK)
          check(
            "participation-in-range",
            scope,
            bridges.where(
              col("participationCoefficient") < 0 || col("participationCoefficient") >= 1
            ),
            hard = true,
            "participation coefficients outside [0, 1)"
          )
          val top = bridges
            .where(col("selected"))
            .orderBy("bridgeRank")
            .select(
              "bridgeRank",
              "id",
              "componentId",
              "communityId",
              "degree",
              "crossCommunityDegree",
              "distinctOtherCommunities",
              "distinctNeighbourCommunities",
              "participationCoefficient"
            )
            .collect()
          val pq = quantiles(bridges.where(col("degree") > 0), "participationCoefficient")
          put(
            s"[$scope] bridges",
            ujson.Obj(
              "participationMinMedianP95Max(degree>0)" -> pq,
              "researchersWithPositiveParticipation" -> num(
                bridges.where(col("participationCoefficient") > 0).count()
              ),
              "crossCommunityDegreeMinMedianP95Max" -> quantiles(bridges, "crossCommunityDegree"),
              "top" -> ujson.Arr.from(
                top.map(r =>
                  ujson.Obj(
                    "rank" -> num(r.getInt(0).toLong),
                    "researcherId" -> r.getString(1),
                    "componentId" -> r.getString(2),
                    "communityId" -> r.getString(3),
                    "degree" -> num(r.getLong(4)),
                    "crossCommunityDegree" -> num(r.getLong(5)),
                    "distinctOtherCommunities" -> num(r.getLong(6)),
                    "distinctNeighbourCommunities" -> num(r.getLong(7)),
                    "participationCoefficient" -> dbl(r.getDouble(8))
                  )
                )
              )
            )
          )
          sm ++= Seq(
            "participationP95" -> pq.arr(2).numOpt.getOrElse(Double.NaN),
            "participationMax" -> pq.arr(3).numOpt.getOrElse(Double.NaN),
            "topParticipation" -> top.headOption.map(_.getDouble(8)).getOrElse(Double.NaN)
          )
          iterationLog += ujson.Obj(
            "mode" -> mode,
            "window" -> wkey,
            "lpaIterations" -> num(lpa.iterations.toLong),
            "lpaConverged" -> ujson.Bool(lpa.converged)
          )

          val tables = mutable.ArrayBuffer(
            tag(communityTable, "label-propagation", cfg.lpaParameters),
            tag(
              members.select(
                col("id").as("researcherId"),
                col("componentId"),
                col("communityId"),
                col("communitySize")
              ),
              "label-propagation",
              cfg.lpaParameters
            ),
            tag(
              crossEdges.select(
                col("edgeId"),
                col("src").as("lowResearcherId"),
                col("dst").as("highResearcherId"),
                col("weight"),
                col("componentId"),
                col("srcCommunityId").as("lowCommunityId"),
                col("dstCommunityId").as("highCommunityId")
              ),
              "label-propagation",
              cfg.lpaParameters
            ),
            tag(
              bridges.withColumnRenamed("id", "researcherId"),
              "participation-coefficient",
              cfg.bridgeParameters
            )
          )

          // ---- Job 5 (path window only) ----
          if (ws, we) == cfg.pathWindow then
            step(s"[$scope] job 5 benchmark selection")
            val seed = cfg.seed
            val h = xxhash64(lit(seed), col("id"))
            val comps = inScope(compAll).select("componentId", "componentSize")
            val largest = comps
              .orderBy(col("componentSize").desc, col("componentId").asc)
              .limit(1)
              .collect()
              .head
            val largestId = largest.getString(0)
            val sample = nodes
              .where(col("componentId") === largestId)
              .withColumn("h", h)
              .orderBy("h", "id")
              .limit(cfg.sampleSources)
              .collect()
              .map(_.getString(0))
              .toSeq
            val benchSources = sample.take(2)
            val smallComps = comps
              .where(col("componentSize").between(3, 20))
              .withColumn("h", xxhash64(lit(seed), col("componentId")))
              .orderBy("h", "componentId")
              .limit(3)
              .collect()
              .map(_.getString(0))
              .toSeq
            val smallSources = smallComps.map(c =>
              nodes
                .where(col("componentId") === c)
                .withColumn("h", h)
                .orderBy("h", "id")
                .limit(1)
                .collect()
                .head
                .getString(0)
            )
            val singleton = comps
              .where(col("componentSize") === 1)
              .join(nodes, "componentId")
              .withColumn("h", h)
              .orderBy("h", "id")
              .limit(1)
              .collect()
              .map(_.getAs[String]("id"))
              .headOption
            val allSources = (sample ++ smallSources).distinct
            put(
              s"[$scope] paths.selection",
              ujson.Obj(
                "seed" -> num(seed),
                "rule" -> "hash = xxhash64(seed, id) ascending, ties by id; sample = first sampleSources members of the largest component (largest size, then smallest componentId); benchmark sources = first 2 of the sample; targets of a benchmark source = for each distance d in {1,2,3,4,5,6,eccentricity}, the reachable node at distance d with the smallest hash; small components = 3 components of size 3..20 with the smallest xxhash64(seed, componentId), source = smallest-hash member, target = farthest member (ties smallest hash); crossing pairs = (benchmark source 1, small source 1), (small source 1, small source 2), (benchmark source 2, smallest-hash singleton researcher)",
                "largestComponentId" -> largestId,
                "largestComponentSize" -> num(largest.getLong(1)),
                "sampleSources" -> ujson.Arr.from(sample.map(ujson.Str(_))),
                "smallComponents" -> ujson.Arr.from(smallComps.map(ujson.Str(_)))
              )
            )

            step(s"[$scope] job 5 bfs")
            val bfs = ShortestPaths.bfs(
              edges.select("src", "dst"),
              spark.createDataFrame(
                allSources.map(Row(_)).asJava,
                StructType(Seq(f("source", StringType)))
              ),
              cfg.bfsMaxIterations,
              cfg.checkpointEvery
            )
            val visited = bfs.visited.persist(StorageLevel.MEMORY_AND_DISK)
            record(
              "bfs-finished",
              scope,
              if bfs.frontierSizes.lastOption.contains(0L) then 0 else 1,
              true,
              s"BFS ran out of new nodes within ${cfg.bfsMaxIterations} levels",
              Seq(s"levels=${bfs.iterations}")
            )
            put(
              s"[$scope] paths.bfs",
              ujson.Obj(
                "sources" -> num(allSources.size.toLong),
                "levels" -> num(bfs.iterations.toLong),
                "newNodesPerLevel" -> ujson.Arr.from(bfs.frontierSizes.map(num))
              )
            )
            check(
              "bfs-stays-in-component",
              scope,
              visited
                .join(nodes.select(col("id").as("source"), col("componentId").as("c1")), "source")
                .join(nodes.select(col("id"), col("componentId").as("c2")), "id")
                .where(col("c1") =!= col("c2")),
              hard = true,
              "BFS reached a node outside the source's component"
            )

            // Benchmark pairs.
            val byDist = visited
              .where(col("source").isin(benchSources*) && col("dist") > 0)
              .withColumn("h", h)
              .groupBy("source", "dist")
              .agg(min(struct(col("h"), col("id"))).getField("id").as("target"))
              .collect()
              .map(r => (r.getString(0), r.getInt(1), r.getString(2)))
            val within = benchSources.zipWithIndex.flatMap { (s, i) =>
              val mine = byDist.filter(_._1 == s)
              val ecc = mine.map(_._2).maxOption.getOrElse(0)
              (Seq(1, 2, 3, 4, 5, 6).filter(_ <= ecc) :+ ecc).distinct.flatMap(d =>
                mine
                  .find(_._2 == d)
                  .map(t => (s"L${i + 1}-d$d", "within-largest-component", s, t._3))
              )
            }
            val small = smallSources.zipWithIndex.flatMap { (s, i) =>
              visited
                .where(col("source") === s)
                .withColumn("h", h)
                .orderBy(col("dist").desc, col("h"), col("id"))
                .limit(1)
                .collect()
                .headOption
                .filter(_.getAs[Int]("dist") > 0)
                .map(r => (s"S${i + 1}", "within-small-component", s, r.getAs[String]("id")))
            }
            val crossing = Seq(
              benchSources.headOption
                .zip(smallSources.headOption)
                .map((a, b) => ("X1", "cross-component", a, b)),
              smallSources.headOption
                .zip(smallSources.drop(1).headOption)
                .map((a, b) => ("X2", "cross-component", a, b)),
              benchSources
                .drop(1)
                .headOption
                .zip(singleton)
                .map((a, b) => ("X3", "cross-component", a, b))
            ).flatten
            val pairRows =
              (within ++ small ++ crossing).map((id, kind, s, t) => Row(id, kind, s, t))
            val pairs = spark
              .createDataFrame(
                pairRows.asJava,
                StructType(
                  Seq(
                    f("pairId", StringType),
                    f("kind", StringType),
                    f("source", StringType),
                    f("target", StringType)
                  )
                )
              )
              .join(
                nodes.select(col("id").as("source"), col("componentId").as("sourceComponentId")),
                "source"
              )
              .join(
                nodes.select(col("id").as("target"), col("componentId").as("targetComponentId")),
                "target"
              )
              .persist(StorageLevel.MEMORY_AND_DISK)
            step(s"[$scope] job 5 paths")
            val samePairs = pairs.where(col("sourceComponentId") === col("targetComponentId"))
            val found = ShortestPaths
              .paths(visited, samePairs.select("pairId", "source", "target"), cfg.bfsMaxIterations)
              .persist(StorageLevel.MEMORY_AND_DISK)
            check(
              "same-component-pair-has-path",
              scope,
              samePairs.join(found.select("pairId"), Seq("pairId"), "left_anti").select("pairId"),
              hard = true,
              "same-component benchmark pairs without a path"
            )
            check(
              "cross-pair-components-differ",
              scope,
              pairs.where(
                col("kind") === "cross-component" && col("sourceComponentId") === col(
                  "targetComponentId"
                )
              ),
              hard = true,
              "cross-component benchmark pairs that share a component"
            )
            val benchmark = pairs
              .join(found.select("pairId", "length", "nodes"), Seq("pairId"), "left")
              .withColumn(
                "status",
                when(
                  col("sourceComponentId") =!= col("targetComponentId"),
                  concat(
                    lit("no-path: different components ("),
                    col("sourceComponentId"),
                    lit(" vs "),
                    col("targetComponentId"),
                    lit(") in this mode and window")
                  )
                )
                  .when(col("length").isNotNull, lit("path-found"))
                  .otherwise(lit("no-path: not reached"))
              )
              .withColumn("selectionSeed", lit(seed))
              .persist(StorageLevel.MEMORY_AND_DISK)
            val hopEdges = ShortestPaths.hopEdgeIds(
              ShortestPaths.hops(found),
              edges.select("src", "dst", "edgeId")
            )
            check(
              "path-hop-is-coauthor-edge",
              scope,
              hopEdges.where(col("edgeId").isNull),
              hard = true,
              "path hops that are not coauthor edges of this mode and window"
            )
            check(
              "path-hop-not-possible-same-only",
              scope,
              hopEdges
                .where(col("edgeId").isNull)
                .join(psMode, Seq("lowResearcherId", "highResearcherId")),
              hard = true,
              "path hops that exist only as possible-same links"
            )
            val support = inScope(supAll)
              .groupBy("edgeId")
              .agg(
                array_sort(collect_list(col("workId"))).as("supportingWorkIds"),
                count(lit(1)).as("supportingWorkCount")
              )
            val hopsWithWorks =
              hopEdges.join(support, Seq("edgeId"), "left").persist(StorageLevel.MEMORY_AND_DISK)
            check(
              "path-hop-has-supporting-works",
              scope,
              hopsWithWorks.where(
                col("supportingWorkCount").isNull || col("supportingWorkCount") === 0
              ),
              hard = true,
              "path hops without supporting works"
            )
            put(
              s"[$scope] paths.benchmark",
              ujson.Arr.from(
                benchmark
                  .orderBy("pairId")
                  .select("pairId", "kind", "source", "target", "status", "length")
                  .collect()
                  .map(r =>
                    ujson.Obj(
                      "pairId" -> r.getString(0),
                      "kind" -> r.getString(1),
                      "source" -> r.getString(2),
                      "target" -> r.getString(3),
                      "status" -> r.getString(4),
                      "length" -> Option(r.get(5))
                        .fold(ujson.Null: ujson.Value)(v => num(v.asInstanceOf[Int].toLong))
                    )
                  )
              )
            )
            put(
              s"[$scope] paths.evidence",
              ujson.Obj(
                "hops" -> num(hopsWithWorks.count()),
                "supportingWorkRefs" -> num(
                  Option(hopsWithWorks.agg(sum("supportingWorkCount")).head().get(0))
                    .fold(0L)(_.asInstanceOf[Long])
                )
              )
            )

            // Sampled path length in the largest component.
            val hist = ShortestPaths
              .histogram(visited.where(col("source").isin(sample*)))
              .collect()
              .map(r => (r.getString(0), r.getInt(1), r.getLong(2)))
              .toSeq
            val est = ShortestPaths.estimate(hist)
            put(
              s"[$scope] paths.largestComponentEstimate",
              ujson.Obj(
                "componentId" -> largestId,
                "method" -> "exact BFS distances from a seeded uniform sample of source researchers to every reachable researcher in the component; average path length = mean over all (sampled source, target) pairs; standard error = sd of per-source means / sqrt(sources); effective diameter = interpolated 90th percentile of those distances",
                "sampleSources" -> num(sample.size.toLong),
                "seed" -> num(seed),
                "pairsMeasured" -> num(est.pairs),
                "averagePathLength" -> dbl(est.averagePathLength),
                "standardError" -> dbl(est.standardError),
                "effectiveDiameter90" -> dbl(est.effectiveDiameter),
                "maxObservedDistance" -> num(est.maxObserved.toLong),
                "limitations" -> "a lower bound on the true diameter; sources are uniform over researchers, so the estimate weights hubs and periphery by their share of researchers; with 10 sources the standard error describes source-to-source variation only"
              )
            )
            sm ++= Seq(
              "averagePathLength" -> est.averagePathLength,
              "effectiveDiameter90" -> est.effectiveDiameter,
              "pathsFound" -> benchmark.where(col("status") === "path-found").count().toDouble
            )
            val pp =
              s"""{"edges":"coauthor_edge","parentTieBreak":"smallest-predecessor-id","seed":$seed,"sampleSources":${cfg.sampleSources}}"""
            tables += tag(
              benchmark.select(
                "pairId",
                "kind",
                "source",
                "target",
                "sourceComponentId",
                "targetComponentId",
                "status",
                "length",
                "nodes",
                "selectionSeed"
              ),
              "multi-source-bfs",
              pp
            )
            tables += tag(
              hopsWithWorks.select(
                "pairId",
                "hopIndex",
                "fromResearcherId",
                "toResearcherId",
                "edgeId",
                "supportingWorkIds",
                "supportingWorkCount"
              ),
              "multi-source-bfs",
              pp
            )
            tables += tag(
              ShortestPaths
                .histogram(visited.where(col("source").isin(sample*)))
                .withColumn("componentId", lit(largestId)),
              "multi-source-bfs",
              pp
            )
          perWindow += tables.toSeq

        step(s"[$mode] write tables")
        def all(i: Int) = perWindow.flatMap(_.lift(i)).reduce(_ unionByName _)
        writeTable("community", all(0))
        writeTable("researcher_community", all(1))
        writeTable("cross_community_edge", all(2))
        writeTable("researcher_bridge", all(3))
        if perWindow.exists(_.size > 4) then
          writeTable("benchmark_pair", all(4))
          writeTable("path_hop", all(5))
          writeTable("path_length_sample", all(6))

    // ---- Delta and manifest -------------------------------------------------------------------------
    val delta = ujson.Arr.from(
      for
        (ws, we) <- windows
        key = s"$ws-$we"
        fm <- summary.get(("false", key)).toSeq
        tm <- summary.get(("true", key)).toSeq
        k <- fm.keys.toSeq if tm.contains(k)
      yield ujson.Obj(
        "window" -> key,
        "measure" -> k,
        "false" -> dbl(fm(k)),
        "true" -> dbl(tm(k)),
        "trueMinusFalse" -> dbl(tm(k) - fm(k))
      )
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
        "localEveryIteration" -> true
      ),
      "edgeRule" -> "only coauthor_edge rows are edges; possible_same is read only to prove that no path hop is a possible-same-only link",
      "componentKey" -> "(includeProbabilisticMerges, windowStart-windowEnd, componentId)",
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
    writeText(s"${cfg.outputUri}/run-manifest.json", ujson.write(manifestJson, indent = 2) + "\n")
    println(
      s"PHASE6R3 manifest written: ${cfg.outputUri}/run-manifest.json status=${manifestJson("status").str}"
    )
    hardFailures.foreach(i =>
      System.err.println(
        s"PHASE6R3 HARD INVARIANT FAILED: ${i.name} [${i.scope}] violations=${i.violations}"
      )
    )
    hardFailures.isEmpty
