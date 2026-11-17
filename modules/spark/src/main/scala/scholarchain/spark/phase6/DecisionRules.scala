package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.{Column, DataFrame}
import scholarchain.er.policy.MatchPath

/** Round 1 decision rules over accepted [[scholarchain.core.model.MatchDecision]] rows (columns of
  * [[Inputs.DecisionSchema]]).
  *
  *   - Match path: the single `rulesFired` entry that starts with `path:`, read with
  *     entity-resolution's [[MatchPath]] vocabulary. Zero entries, more than one, or an unknown
  *     path name is a violation. The part-file name is never consulted.
  *   - Record kind: from the `sourceId` prefix (`mnt:` researcher mention, `work:` work). The
  *     `targetId` must have the same prefix.
  *   - Dedupe: on the unordered pair `(min(sourceId, targetId), max(sourceId, targetId))` per kind;
  *     when duplicates carry different paths the lowest [[MatchPath.order]] wins (exact-id >
  *     deterministic-bibliographic > probabilistic > llm-adjudicated).
  */
object DecisionRules:
  val PathPrefix = "path:"
  val ResearcherKind = "researcher"
  val WorkKind = "work"

  /** Paths whose accepts merge researchers in the refined clustering. */
  val MergingPaths: Set[MatchPath] = Set(MatchPath.ExactId, MatchPath.DeterministicBibliographic)

  def kindOf(id: Column): Column =
    when(id.startsWith("mnt:"), lit(ResearcherKind)).when(id.startsWith("work:"), lit(WorkKind))

  private def rankOf(path: Column): Column =
    MatchPath.values.foldLeft(lit(null).cast("int")) { (acc, p) =>
      when(path === p.wire, lit(p.order)).otherwise(acc)
    }

  def pathOfRank(rank: Column): Column =
    MatchPath.values.foldLeft(lit(null).cast("string")) { (acc, p) =>
      when(rank === p.order, lit(p.wire)).otherwise(acc)
    }

  /** Adds `pathEntryCount`, `matchPath`, `pathRank`, `kind`, and `violation` (null when valid). */
  def classify(decisions: DataFrame, expectedOutcome: String): DataFrame =
    val entries = filter(col("rulesFired"), (r: Column) => r.startsWith(PathPrefix))
    decisions
      .withColumn("pathEntryCount", size(entries))
      .withColumn(
        "matchPath",
        when(size(entries) === 1, regexp_replace(element_at(entries, 1), "^" + PathPrefix, ""))
      )
      .withColumn("pathRank", rankOf(col("matchPath")))
      .withColumn("kind", kindOf(col("sourceId")))
      .withColumn(
        "violation",
        when(col("pathEntryCount") === 0, lit("no-path-entry"))
          .when(col("pathEntryCount") > 1, lit("multiple-path-entries"))
          .when(col("pathRank").isNull, lit("unknown-path"))
          .when(col("kind").isNull, lit("unknown-kind"))
          .when(
            kindOf(col("targetId")).isNull || kindOf(col("targetId")) =!= col("kind"),
            lit("kind-mismatch")
          )
          .when(col("decision") =!= expectedOutcome, lit("unexpected-outcome"))
          .when(col("sourceId") === col("targetId"), lit("self-pair"))
      )

  /** Valid rows deduplicated on `(kind, lowId, highId)`. Columns: kind, lowId, highId, matchPath,
    * pathRank, rowCount, distinctPathCount, paths, decisionIds, pathConflict.
    */
  def dedupe(valid: DataFrame): DataFrame =
    valid
      .withColumn("lowId", least(col("sourceId"), col("targetId")))
      .withColumn("highId", greatest(col("sourceId"), col("targetId")))
      .groupBy(col("kind"), col("lowId"), col("highId"))
      .agg(
        min(col("pathRank")).as("pathRank"),
        count(lit(1)).as("rowCount"),
        countDistinct(col("matchPath")).as("distinctPathCount"),
        sort_array(collect_set(col("matchPath"))).as("paths"),
        sort_array(collect_list(col("decisionId"))).as("decisionIds")
      )
      .withColumn("matchPath", pathOfRank(col("pathRank")))
      .withColumn("pathConflict", col("distinctPathCount") > 1)
