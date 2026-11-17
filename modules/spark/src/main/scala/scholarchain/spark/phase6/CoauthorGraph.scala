package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.{Column, DataFrame}
import scholarchain.core.model.TimeWindow

/** Job 2: temporal weighted coauthorship graph.
  *
  * Input pairs are core `MentionPairCandidate` records (two author positions on one source work,
  * Hadoop J08, exported by J09). They are mapped to canonical researchers and canonical works;
  * pairs whose two ends resolve to one researcher are self-pairs and are dropped and counted. Each
  * logical pair is stored once as `(lowResearcherId, highResearcherId)` with `low < high`
  * (core [[scholarchain.core.ids.ResearcherPair]] order: `String.compareTo` on the ID).
  *
  * The same pair seen on several source records of one canonical work (for example the DBLP and
  * OpenAlex record of one DOI) is one joint publication. The year of a joint publication is the
  * canonical work's year; a work without a year is kept in the pair-work table with a null year,
  * is excluded from every window, and is counted.
  *
  * Edge weight = `jointPublicationCount` in the window (the formula is owned by this stage).
  */
object CoauthorGraph:

  final case class Mapped(pairs: DataFrame, quarantine: DataFrame)

  /** Maps `pairs` ([[Inputs.PairSchema]]) to researchers and canonical works. Output columns:
    * canonicalWorkId, year, lowResearcherId, highResearcherId, isSelfPair, plus the source slot
    * columns. Unmapped rows go to `quarantine` with a reason.
    */
  def mapPairs(
      pairs: DataFrame,
      mentionMap: DataFrame,
      members: DataFrame,
      works: DataFrame
  ): Mapped =
    val m = mentionMap.select("mentionId", "researcherId")
    val joined = pairs
      .join(
        m.withColumnRenamed("mentionId", "leftMentionId")
          .withColumnRenamed("researcherId", "leftResearcherId"),
        Seq("leftMentionId"),
        "left"
      )
      .join(
        m.withColumnRenamed("mentionId", "rightMentionId")
          .withColumnRenamed("researcherId", "rightResearcherId"),
        Seq("rightMentionId"),
        "left"
      )
      .join(members.select("workId", "canonicalWorkId"), Seq("workId"), "left")
      .join(
        works.select(
          col("workId").as("canonicalWorkId"),
          col("year").as("canonicalYear"),
          lit(true).as("workExists")
        ),
        Seq("canonicalWorkId"),
        "left"
      )
      .withColumn(
        "quarantineReason",
        when(
          col("leftResearcherId").isNull || col("rightResearcherId").isNull,
          lit("missing-researcher")
        )
          .when(col("canonicalWorkId").isNull || col("workExists").isNull, lit("missing-work"))
      )
    val ok = joined
      .where(col("quarantineReason").isNull)
      .withColumn("lowResearcherId", least(col("leftResearcherId"), col("rightResearcherId")))
      .withColumn("highResearcherId", greatest(col("leftResearcherId"), col("rightResearcherId")))
      .withColumn("isSelfPair", col("lowResearcherId") === col("highResearcherId"))
      .withColumn("pairYear", col("year"))
      .withColumn("year", col("canonicalYear"))
      .drop("canonicalYear", "workExists", "quarantineReason")
    Mapped(ok, joined.where(col("quarantineReason").isNotNull))

  /** One row per (pair, canonical work): the full supporting-work list, including undated works.
    * `sourcePairRows` is how many source-record pairs were aggregated into the row.
    */
  def pairWorks(mappedNonSelf: DataFrame): DataFrame =
    mappedNonSelf
      .groupBy("lowResearcherId", "highResearcherId", "canonicalWorkId")
      .agg(
        first(col("year"), ignoreNulls = true).as("year"),
        count(lit(1)).as("sourcePairRows"),
        max(col("teamSize")).as("maxSourceTeamSize"),
        sort_array(collect_set(col("source"))).as("sources")
      )
      .withColumnRenamed("canonicalWorkId", "workId")

  def inWindow(year: Column, w: TimeWindow): Column =
    year.isNotNull && year >= w.startYear && year <= w.endYear

  /** Windowed `COAUTHORED_WITH` edges. Every row carries `windowStart` and `windowEnd`.
    * `representativeWorkIds` follows core's rule (year ascending, then work ID ascending, first
    * `cap`), which on ASCII `work:` IDs equals Spark's struct ordering.
    */
  def windowEdges(
      pairWork: DataFrame,
      windows: Seq[TimeWindow],
      policyVersion: String,
      cap: Int
  ): DataFrame =
    windows
      .map { w =>
        pairWork
          .where(inWindow(col("year"), w))
          .groupBy("lowResearcherId", "highResearcherId")
          .agg(
            countDistinct(col("workId")).as("jointPublicationCount"),
            min(col("year")).as("firstCollaborationYear"),
            max(col("year")).as("lastCollaborationYear"),
            slice(sort_array(collect_list(struct(col("year"), col("workId")))), 1, cap)
              .getField("workId")
              .as("representativeWorkIds")
          )
          .withColumn("windowStart", lit(w.startYear))
          .withColumn("windowEnd", lit(w.endYear))
      }
      .reduce(_ unionByName _)
      .withColumn("policyVersion", lit(policyVersion))
      .withColumn("weight", col("jointPublicationCount").cast("double"))
      .withColumn(
        "edgeId",
        CoreIds.coauthorEdgeIdUdf(
          col("lowResearcherId"),
          col("highResearcherId"),
          col("windowStart"),
          col("windowEnd"),
          col("policyVersion")
        )
      )

  /** The full supporting-work list of every windowed edge: one row per (edge, work). */
  def supportingWorks(pairWork: DataFrame, edges: DataFrame, windows: Seq[TimeWindow]): DataFrame =
    windows
      .map { w =>
        pairWork
          .where(inWindow(col("year"), w))
          .select("lowResearcherId", "highResearcherId", "workId", "year")
          .withColumn("windowStart", lit(w.startYear))
          .withColumn("windowEnd", lit(w.endYear))
      }
      .reduce(_ unionByName _)
      .join(
        edges.select("lowResearcherId", "highResearcherId", "windowStart", "windowEnd", "edgeId"),
        Seq("lowResearcherId", "highResearcherId", "windowStart", "windowEnd")
      )
