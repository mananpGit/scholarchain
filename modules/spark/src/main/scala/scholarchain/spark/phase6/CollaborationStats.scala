package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.apache.spark.sql.{DataFrame, Row}
import scholarchain.core.CoreError
import scholarchain.core.ids.{ResearcherId, WorkId}
import scholarchain.core.model.{Provenance, ResearcherMetrics, TimeWindow}
import scholarchain.core.wire.SchemaVersions

/** Job 3: researcher collaboration breadth and team-size statistics for one window.
  *
  * Team size (human decision 4, Round 1 review): the team size of a canonical work is
  * `work.maxSourceTeamSize`, the largest J07 team over the work's source records. The coauthors of a
  * researcher on that work are `max(maxSourceTeamSize - 1, 0)`. The canonical
  * `work.distinctResearcherCount` is carried next to it with a `teamSizeDiffers` flag; it is never
  * used in a measure.
  *
  * Per researcher `r` and window `w` (works whose canonical year is in `w`; undated works are in no
  * window):
  *   - `publicationCount` P = distinct works of `r` (AUTHORED).
  *   - `totalCoauthorOccurrences` T = sum over those works of `max(maxSourceTeamSize - 1, 0)`.
  *   - `averageCoauthorsPerPaper` A = T / P.
  *   - `maximumCoauthorsOnOnePaper` M = max over those works of `max(maxSourceTeamSize - 1, 0)`.
  *   - `maximumTeamWorkIds`: the works reaching M (only when M > 0), capped by core's rule (year
  *     ascending, then work ID ascending, first `cap`, stored sorted by work ID); the full list is a
  *     separate table and `maximumTeamWorkCount` is its size.
  *   - `distinctCoauthorCount` C = number of `COAUTHORED_WITH` edges of `r` in `w` (graph degree).
  *   - `weightedDegree` W = sum of those edges' weights (weight = joint publications in `w`).
  *
  * T, A and M come from team sizes; C and W come from coauthor edges. The two sources can disagree
  * (for example when one person's mentions on two source records of one work are not merged), so
  * core's cross-measure rules (`M <= C`, `C <= T`) need not hold; the runner counts such rows.
  */
object CollaborationStats:

  /** AUTHORED rows of one window joined with their work's team sizes. `authored`: researcherId,
    * workId, year. `works`: workId, maxSourceTeamSize, distinctResearcherCount.
    */
  def researcherWorks(authored: DataFrame, works: DataFrame, w: TimeWindow): DataFrame =
    authored
      .where(CoauthorGraph.inWindow(col("year"), w))
      .select("researcherId", "workId", "year")
      .join(
        works.select("workId", "maxSourceTeamSize", "distinctResearcherCount"),
        Seq("workId"),
        "left"
      )
      .withColumn("coauthorsOnPaper", greatest(col("maxSourceTeamSize") - 1, lit(0)))
      .withColumn("teamSizeDiffers", col("maxSourceTeamSize") =!= col("distinctResearcherCount"))

  final case class Result(metrics: DataFrame, maxTeamWorks: DataFrame)

  /** `rw` from [[researcherWorks]]; `edges`: lowResearcherId, highResearcherId, weight (one
    * window). One metrics row per researcher with at least one work in the window.
    */
  def metrics(rw: DataFrame, edges: DataFrame, cap: Int): Result =
    val base = rw
      .groupBy("researcherId")
      .agg(
        countDistinct(col("workId")).as("publicationCount"),
        sum(col("coauthorsOnPaper")).as("totalCoauthorOccurrences"),
        max(col("coauthorsOnPaper")).as("maximumCoauthorsOnOnePaper"),
        sum(when(col("teamSizeDiffers"), 1).otherwise(0))
          .cast("long")
          .as("teamSizeDisagreementWorkCount")
      )
    val maxTeamWorks = rw
      .join(base.select("researcherId", "maximumCoauthorsOnOnePaper"), Seq("researcherId"))
      .where(
        col("maximumCoauthorsOnOnePaper") > 0 && col("coauthorsOnPaper") === col(
          "maximumCoauthorsOnOnePaper"
        )
      )
      .select("researcherId", "workId", "year", "coauthorsOnPaper")
    val maxTeamAgg = maxTeamWorks
      .groupBy("researcherId")
      .agg(
        count(lit(1)).as("maximumTeamWorkCount"),
        array_sort(
          slice(sort_array(collect_list(struct(col("year"), col("workId")))), 1, cap)
            .getField("workId")
        )
          .as("maximumTeamWorkIds")
      )
    val ends = edges
      .select(col("lowResearcherId").as("researcherId"), col("weight"))
      .unionByName(edges.select(col("highResearcherId").as("researcherId"), col("weight")))
      .groupBy("researcherId")
      .agg(count(lit(1)).as("distinctCoauthorCount"), sum(col("weight")).as("weightedDegree"))
    val m = base
      .join(maxTeamAgg, Seq("researcherId"), "left")
      .join(ends, Seq("researcherId"), "left")
      .withColumn("maximumTeamWorkCount", coalesce(col("maximumTeamWorkCount"), lit(0L)))
      .withColumn(
        "maximumTeamWorkIds",
        coalesce(col("maximumTeamWorkIds"), array().cast("array<string>"))
      )
      .withColumn("distinctCoauthorCount", coalesce(col("distinctCoauthorCount"), lit(0L)))
      .withColumn("weightedDegree", coalesce(col("weightedDegree"), lit(0.0)))
      .withColumn(
        "averageCoauthorsPerPaper",
        when(col("publicationCount") > 0, col("totalCoauthorOccurrences") / col("publicationCount"))
          .otherwise(lit(0.0))
      )
      .select(
        "researcherId",
        "publicationCount",
        "distinctCoauthorCount",
        "totalCoauthorOccurrences",
        "averageCoauthorsPerPaper",
        "maximumCoauthorsOnOnePaper",
        "maximumTeamWorkCount",
        "maximumTeamWorkIds",
        "weightedDegree",
        "teamSizeDisagreementWorkCount"
      )
    Result(m, maxTeamWorks)

  /** The name of a broken core rule: `<field>: <core message>` for a field error, else the
    * error's text.
    */
  def ruleName(e: CoreError): String = e match
    case CoreError.InvalidField(field, reason) => s"$field: $reason"
    case other => other.toString

  /** Core rules that one assembled metrics row breaks under `ResearcherMetrics.validateWithCap`.
    * The row needs the [[metrics]] columns plus `componentId` (string), `coreness` (int) and
    * `maximumTeamWorksUri` (string, nullable). Empty when the row passes.
    */
  def brokenRules(r: Row, w: TimeWindow, cap: Int, prov: Provenance): Seq[String] =
    def fail(e: Any): Nothing = throw IllegalArgumentException(e.toString)
    val m = ResearcherMetrics(
      SchemaVersions.ResearcherMetrics.current,
      ResearcherId.parse(r.getAs[String]("researcherId")).fold(fail, identity),
      r.getAs[Long]("publicationCount"),
      r.getAs[Long]("distinctCoauthorCount"),
      r.getAs[Long]("totalCoauthorOccurrences"),
      r.getAs[Double]("averageCoauthorsPerPaper"),
      r.getAs[Int]("maximumCoauthorsOnOnePaper"),
      r.getAs[Long]("maximumTeamWorkCount"),
      r.getSeq[String](r.fieldIndex("maximumTeamWorkIds"))
        .map(id => WorkId.parse(id).fold(fail, identity))
        .toSeq,
      Option(r.getAs[String]("maximumTeamWorksUri")),
      r.getAs[Double]("weightedDegree"),
      r.getAs[String]("componentId"),
      None,
      None,
      Some(r.getAs[Int]("coreness")),
      w.startYear,
      w.endYear,
      prov
    )
    ResearcherMetrics.validateWithCap(m, cap).fold(_.map(ruleName).distinct.sorted, _ => Nil)

  /** Adds `coreContractViolation` (boolean) and `brokenRules` (array<string>, empty when the row
    * passes) to assembled metrics rows (human decision on Round 2, option (c): rows are kept and
    * flagged, nothing is recomputed).
    */
  def flagCoreContract(metrics: DataFrame, w: TimeWindow, cap: Int, prov: Provenance): DataFrame =
    val schema = metrics.schema
      .add(StructField("coreContractViolation", BooleanType, nullable = false))
      .add(
        StructField("brokenRules", ArrayType(StringType, containsNull = false), nullable = false)
      )
    val rows = metrics.rdd.map { r =>
      val rules = brokenRules(r, w, cap, prov)
      Row.fromSeq(r.toSeq ++ Seq(rules.nonEmpty, rules))
    }
    metrics.sparkSession.createDataFrame(rows, schema)
