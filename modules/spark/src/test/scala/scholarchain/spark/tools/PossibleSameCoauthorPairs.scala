package scholarchain.spark.tools

import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.*
import scholarchain.spark.phase6.Inputs

/** Read-only report (Round 5c item 8): researcher pairs that are both a possible-same pair and a
  * genuine coauthor pair, per mode. Counts how many share an ORCID or a source author key (over
  * the pair's mentions in resolves_to), how many coincide with the J09 slot pairs whose two
  * positions share a source author key (Round 1 `pairs.sameAuthorKeyPairs`), and the distribution
  * of their jointPublicationCount in the all-years window. Writes nothing.
  * Usage: PossibleSameCoauthorPairs <round-1 output URI> <J09 export URI>
  */
object PossibleSameCoauthorPairs:
  def main(args: Array[String]): Unit =
    val (r1, hx) = (args(0), args(1))
    val spark = SparkSession
      .builder()
      .master("local[8]")
      .appName("phase6-possible-same-coauthor-pairs")
      .config("spark.sql.shuffle.partitions", "64")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    def say(s: String): Unit = println(s"PSC $s")
    def t(n: String) = spark.read.parquet(s"$r1/tables/$n")
    val M = "includeProbabilisticMerges"
    try
      val ps = t("possible_same")
        .select(
          least(col("lowResearcherId"), col("highResearcherId")).as("low"),
          greatest(col("lowResearcherId"), col("highResearcherId")).as("high"),
          col(M).cast("boolean").as(M)
        )
        .distinct()
      val edges = t("coauthor_edge")
        .where(col("windowStart") === 1000 && col("windowEnd") === 2027)
        .select(
          col("lowResearcherId").as("low"),
          col("highResearcherId").as("high"),
          col("jointPublicationCount"),
          col(M).cast("boolean").as(M)
        )
      val both = ps.join(edges, Seq("low", "high", M)).cache()
      val mentions = t("resolves_to").select(
        col("mentionId"),
        col("researcherId"),
        col("orcid"),
        when(
          col("sourceAuthorKey").isNotNull,
          concat_ws("|", col("source"), col("sourceAuthorKey"))
        )
          .as("authorKey"),
        col(M).cast("boolean").as(M)
      )
      val perResearcher = mentions
        .groupBy("researcherId", M)
        .agg(collect_set("orcid").as("orcids"), collect_set("authorKey").as("keys"))
      def side(s: String) = perResearcher.select(
        col("researcherId").as(s),
        col(M),
        col("orcids").as(s"${s}Orcids"),
        col("keys").as(s"${s}Keys")
      )
      val flagged = both
        .join(side("low"), Seq("low", M))
        .join(side("high"), Seq("high", M))
        .withColumn("shareOrcid", arrays_overlap(col("lowOrcids"), col("highOrcids")))
        .withColumn("shareAuthorKey", arrays_overlap(col("lowKeys"), col("highKeys")))
        .cache()
      // The J09 slot pairs whose two positions share a source author key, decoded through core.
      val slot = Inputs
        .pairs(spark, s"$hx/pair-candidate")
        .rows
        .where(col("sameAuthorKey"))
        .select(col("leftMentionId"), col("rightMentionId"))
      say(s"slotPairsSameAuthorKey=${slot.count()}")
      val ids = mentions.select("mentionId", "researcherId", M)
      val slotPairs = slot
        .join(
          ids
            .withColumnRenamed("mentionId", "leftMentionId")
            .withColumnRenamed("researcherId", "l"),
          "leftMentionId"
        )
        .join(
          ids
            .withColumnRenamed("mentionId", "rightMentionId")
            .withColumnRenamed("researcherId", "r"),
          Seq("rightMentionId", M)
        )
        .select(
          least(col("l"), col("r")).as("low"),
          greatest(col("l"), col("r")).as("high"),
          col(M),
          (col("l") === col("r")).as("sameResearcher")
        )
      for m <- Seq(false, true) do
        val f = flagged.where(col(M) === m)
        val n = f.count()
        val sp = slotPairs.where(col(M) === m)
        val r = f
          .agg(
            sum(when(col("shareOrcid"), 1L).otherwise(0L)),
            sum(when(col("shareAuthorKey"), 1L).otherwise(0L)),
            sum(when(col("shareOrcid") && col("shareAuthorKey"), 1L).otherwise(0L))
          )
          .head()
        val overlap = f.join(sp.select("low", "high").distinct(), Seq("low", "high")).count()
        say(
          s"mode=$m pairs=$n shareOrcid=${r.get(0)} shareSourceAuthorKey=${r.get(1)} shareBoth=${r.get(2)} " +
            s"overlapWithSameAuthorKeySlotPairs=$overlap slotPairsMappedToOneResearcher=${sp.where(col("sameResearcher")).count()} " +
            s"slotPairsInPossibleSame=${sp.join(ps.where(col(M) === m), Seq("low", "high", M)).count()} " +
            s"slotPairsAsCoauthorEdges=${sp.join(edges.where(col(M) === m), Seq("low", "high", M)).count()}"
        )
        f.groupBy("jointPublicationCount")
          .count()
          .orderBy("jointPublicationCount")
          .collect()
          .foreach(x => say(s"mode=$m jointPublicationCount=${x.get(0)} pairs=${x.get(1)}"))
    finally spark.stop()
