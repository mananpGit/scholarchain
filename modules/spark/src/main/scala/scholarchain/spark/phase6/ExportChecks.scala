package scholarchain.spark.phase6

import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import scholarchain.core.model.EdgeType

/** Round 5a export checks (hard invariants of the Round 4 export).
  *
  *   - Fragment count rule (core `GraphEdge.CoauthorKeys`, `ResearcherMetrics.maximumTeamWorksUri`):
  *     the rows of a list partition matching a URI fragment are the list, and their count equals
  *     the count column of the row that holds the URI. A reader that ignores the fragment reads
  *     every list in the window; the count rule is the guard.
  *   - Unwindowed identity: an exported edge with `windowed = false` has the edge ID that core
  *     computes with no window and no policy version.
  */
object ExportChecks:
  private val Parts = ExportLayout.PartitionColumns

  /** Rows of `owners` whose `countCol` differs from the number of `lists` rows with the same `key`
    * and partitions. Output: key, partitions, expected, actual.
    */
  def listCountMismatch(
      owners: DataFrame,
      lists: DataFrame,
      key: String,
      countCol: String
  ): DataFrame =
    val actual = lists.groupBy((key +: Parts).map(col)*).agg(count(lit(1)).as("actual"))
    owners
      .select((col(key) +: col(countCol).as("expected") +: Parts.map(col))*)
      .join(actual, key +: Parts, "full_outer")
      .withColumn("expected", coalesce(col("expected"), lit(0L)))
      .withColumn("actual", coalesce(col("actual"), lit(0L)))
      .where(col("expected") =!= col("actual"))

  /** 1a: every COAUTHORED_WITH edge has exactly `jointPublicationCount` supporting-work rows. */
  def supportingWorkCountMismatch(edges: DataFrame, supporting: DataFrame): DataFrame =
    listCountMismatch(edges, supporting, "edgeId", "jointPublicationCount")

  /** 1b: every metrics row has exactly `maximumTeamWorkCount` rows in researcher_max_team_work. */
  def maximumTeamCountMismatch(metrics: DataFrame, maxTeam: DataFrame): DataFrame =
    listCountMismatch(metrics, maxTeam, "researcherId", "maximumTeamWorkCount")

  /** Written edge tables re-read from disk: (table, end column a, end column b). */
  val WrittenEdgeTables: Seq[(String, String, String)] = Seq(
    ("coauthor_edge", "lowResearcherId", "highResearcherId"),
    ("path_hop", "fromResearcherId", "toResearcherId"),
    ("cross_community_edge", "lowResearcherId", "highResearcherId")
  )

  /** Rows re-read from written files, and how many of them have a null end or edgeId. */
  final case class Readback(rows: Long, nullRows: Long)

  private def writtenEdgeSchema(a: String, b: String): StructType = StructType(
    Seq(a, b, "edgeId").map(StructField(_, StringType)) ++ Seq(
      StructField("includeProbabilisticMerges", BooleanType),
      StructField("windowStart", IntegerType),
      StructField("windowEnd", IntegerType)
    )
  )

  /** Finding R2: an explicit-schema read of a column that is missing or renamed returns nulls, so
    * the possible-same check alone can pass vacuously. This re-reads the written files the same
    * way and counts the rows and the rows with a null end or edgeId; the runner requires no null
    * rows (a real check) and as many rows as its exported count. That count is itself a read-back
    * of the same written files, so the row comparison is not independent; row non-vacuity comes
    * from export-rows-equal-input in Round4Exports.
    */
  def writtenEdgeReadback(spark: SparkSession, uri: String, a: String, b: String): Readback =
    val r = spark.read
      .schema(writtenEdgeSchema(a, b))
      .parquet(uri)
      .agg(
        count(lit(1)),
        sum(
          when(col(a).isNull || col(b).isNull || col("edgeId").isNull, 1L).otherwise(0L)
        )
      )
      .head()
    Readback(r.getLong(0), Option(r.get(1)).fold(0L)(_.asInstanceOf[Number].longValue))

  /** Re-reads the WRITTEN Parquet files under `uri` (by path, explicit schema: the two end
    * columns, edgeId and the partitions) and returns the rows whose researcher pair is a
    * possible-same pair of the mode and that are not a coauthor edge of the input (same edgeId,
    * pair, mode and window). A coauthor pair can also be a possible-same pair (two researchers who
    * wrote together and were also proposed as one person); such rows are real edges and are not
    * violations. Any returned row is a possible-same link exported as an edge.
    *
    * `possibleSame`: lowResearcherId, highResearcherId (canonical order),
    * includeProbabilisticMerges. `coauthor`: lowResearcherId, highResearcherId, edgeId + partitions.
    */
  def writtenPossibleSameEdges(
      spark: SparkSession,
      uri: String,
      a: String,
      b: String,
      possibleSame: DataFrame,
      coauthor: DataFrame
  ): DataFrame =
    spark.read
      .schema(writtenEdgeSchema(a, b))
      .parquet(uri)
      .select(
        (Seq(
          least(col(a), col(b)).as("lowResearcherId"),
          greatest(col(a), col(b)).as("highResearcherId"),
          col("edgeId")
        ) ++ Parts.map(col))*
      )
      .join(
        possibleSame.select("lowResearcherId", "highResearcherId", "includeProbabilisticMerges"),
        Seq("lowResearcherId", "highResearcherId", "includeProbabilisticMerges")
      )
      .join(
        coauthor.select((Seq("lowResearcherId", "highResearcherId", "edgeId") ++ Parts).map(col)*),
        Seq("lowResearcherId", "highResearcherId", "edgeId") ++ Parts,
        "left_anti"
      )

  /** Unwindowed exported edge tables: (table, edge type, from column, to column). */
  val UnwindowedEdges: Seq[(String, EdgeType, String, String)] = Seq(
    ("authored", EdgeType.Authored, "researcherId", "workId"),
    ("published_in", EdgeType.PublishedIn, "workId", "venueId"),
    ("has_topic", EdgeType.HasTopic, "workId", "topicId"),
    ("affiliated_with", EdgeType.AffiliatedWith, "researcherId", "institutionId"),
    ("resolves_to", EdgeType.ResolvesTo, "mentionId", "researcherId")
  )

  /** 1c: rows with `windowed = false` whose `edgeId` is not core's no-window edge ID (or whose
    * endpoints core rejects). Output: edgeId, expectedEdgeId.
    */
  def unwindowedEdgeIdMismatch(
      df: DataFrame,
      edgeType: EdgeType,
      from: String,
      to: String
  ): DataFrame =
    df.where(!col("windowed"))
      .select(
        col("edgeId"),
        CoreIds.graphEdgeIdNoWindowUdf(edgeType)(col(from), col(to)).as("expectedEdgeId")
      )
      .where(col("edgeId").isNull || col("edgeId") =!= col("expectedEdgeId"))
