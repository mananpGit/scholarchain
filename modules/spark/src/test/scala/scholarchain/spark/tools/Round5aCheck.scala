package scholarchain.spark.tools

import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.*
import scholarchain.spark.phase6.ExportChecks

/** Read-only Round 5a checks on an existing Round 4 export (writes nothing):
  *   - 1a supporting-work count = jointPublicationCount, 1b max-team list count =
  *     maximumTeamWorkCount, 1c unwindowed edge IDs = core no-window IDs, per role;
  *   - list-size maxima and the tie explanation of researcher_max_team_work;
  *   - the singleton-community cause in refined mode, window 1000-2027.
  * Usage: Round5aCheck <round-4 output URI>
  */
object Round5aCheck:
  def main(args: Array[String]): Unit =
    val exportUri = s"${args(0)}/export"
    val spark = SparkSession
      .builder()
      .master("local[8]")
      .appName("phase6-round5a-check")
      .config("spark.sql.shuffle.partitions", "64")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    def say(s: String): Unit = println(s"R5A $s")
    try
      for role <- Seq("primary-refined", "secondary-full") do
        def t(n: String) = spark.read.parquet(s"$exportUri/$role/$n")
        val edges = t("coauthor_edge")
        val sup = t("coauthor_supporting_work")
        val a = ExportChecks.supportingWorkCountMismatch(edges, sup).count()
        say(
          s"1a $role coauthor_edge checked=${edges.count()} supportingRows=${sup.count()} violations=$a"
        )
        val m = t("researcher_metrics")
        val mt = t("researcher_max_team_work")
        val b = ExportChecks.maximumTeamCountMismatch(m, mt).count()
        say(
          s"1b $role researcher_metrics checked=${m.count()} maxTeamRows=${mt.count()} violations=$b"
        )
        for (n, et, from, to) <- ExportChecks.UnwindowedEdges do
          val d = t(n)
          val c = ExportChecks.unwindowedEdgeIdMismatch(d, et, from, to).count()
          say(s"1c $role $n checked=${d.where(!col("windowed")).count()} violations=$c")
        val perEdge = sup.groupBy("edgeId", "windowStart", "windowEnd").count()
        say(
          s"4 $role maxSupportingRowsPerEdge=${perEdge.agg(max("count")).head().get(0)} maxJointPublicationCount=${edges.agg(max("jointPublicationCount")).head().get(0)}"
        )
        val perRes = mt.groupBy("researcherId", "windowStart", "windowEnd").count()
        val r = m
          .agg(
            sum("maximumTeamWorkCount"),
            sum(when(col("maximumTeamWorkCount") > 1, 1L).otherwise(0L)),
            sum(when(col("maximumTeamWorkCount") === 1, 1L).otherwise(0L)),
            sum(when(col("maximumTeamWorkCount") === 0, 1L).otherwise(0L)),
            max("maximumTeamWorkCount")
          )
          .head()
        say(
          s"4 $role maxTeamRows=${mt.count()} metricsRows=${m.count()} maxRowsPerResearcher=${perRes.agg(max("count")).head().get(0)} " +
            s"sumMaximumTeamWorkCount=${r.get(0)} researchersCountAbove1=${r.get(1)} countEq1=${r.get(2)} countEq0=${r.get(3)} maxCount=${r.get(4)}"
        )
      // Coauthor pairs that are also possible-same researcher pairs (Round 1 tables, per mode).
      if args.length > 1 then
        val r1 = args(1)
        val ps = spark.read
          .parquet(s"$r1/tables/possible_same")
          .select(
            least(col("lowResearcherId"), col("highResearcherId")).as("lowResearcherId"),
            greatest(col("lowResearcherId"), col("highResearcherId")).as("highResearcherId"),
            col("includeProbabilisticMerges")
          )
          .distinct()
        val ce = spark.read
          .parquet(s"$r1/tables/coauthor_edge")
          .select("lowResearcherId", "highResearcherId", "includeProbabilisticMerges")
          .distinct()
        ps.join(ce, Seq("lowResearcherId", "highResearcherId", "includeProbabilisticMerges"))
          .groupBy("includeProbabilisticMerges")
          .count()
          .collect()
          .foreach(r => say(s"possibleSameAlsoCoauthorPairs mode=${r.get(0)} pairs=${r.get(1)}"))
        ps.groupBy("includeProbabilisticMerges")
          .count()
          .collect()
          .foreach(r => say(s"possibleSamePairs mode=${r.get(0)} pairs=${r.get(1)}"))
      // Singleton-community cause, refined mode, window 1000-2027.
      def p(n: String) = spark.read
        .parquet(s"$exportUri/primary-refined/$n")
        .where(col("windowStart") === 1000 && col("windowEnd") === 2027)
      val single =
        p("researcher_community").where(col("communitySize") === 1).select("researcherId")
      val joined = single
        .join(p("researcher_bridge").select("researcherId", "degree"), "researcherId")
        .join(p("researcher_metrics").select("researcherId", "componentSize"), "researcherId")
      val b = joined
        .agg(
          count(lit(1)),
          sum(when(col("componentSize") === 1, 1L).otherwise(0L)),
          sum(when(col("componentSize") > 1 && col("degree") === 1, 1L).otherwise(0L)),
          sum(when(col("componentSize") > 1 && col("degree") > 1, 1L).otherwise(0L))
        )
        .head()
      say(
        s"singleton refined/1000-2027 singletonCommunities=${single.count()} joined=${b.get(0)} inSingletonComponent=${b.get(1)} " +
          s"degree1InMultiMemberComponent=${b.get(2)} degreeAbove1InMultiMemberComponent=${b.get(3)}"
      )
    finally spark.stop()
