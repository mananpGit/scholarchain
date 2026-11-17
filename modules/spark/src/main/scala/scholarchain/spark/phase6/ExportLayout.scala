package scholarchain.spark.phase6

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

/** Job 11: export layout, metrics-flag columns and the possible-same guard.
  *
  * Layout: `<export>/<role>/<table>/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>/`
  * with role `primary-refined` (includeProbabilisticMerges = false) or `secondary-full`
  * (includeProbabilisticMerges = true). Every exported row carries the partition columns, an
  * `exportRole` column, a `windowed` column (false for facts that have no window, which are filed
  * under the baseline window) and the four metrics-flag columns in [[FlagColumns]].
  */
object ExportLayout:
  val PartitionColumns: Seq[String] = Seq("includeProbabilisticMerges", "windowStart", "windowEnd")

  /** Metrics-flag columns (core-contract flags of `researcher_metrics`, Round 3 Step 0):
    *   - coreContractViolation: boolean, null when no researcher of the row has a metrics row
    *     in this mode and window or the row has no researcher;
    *   - brokenRules: array<string>, the union of the broken rule names (null as above);
    *   - flaggedResearcherCount: long, researchers of the row whose metrics are flagged (null as
    *     above);
    *   - metricsFlagScope: string, what the flag refers to in this table (never null).
    */
  val FlagColumns: Seq[String] =
    Seq("coreContractViolation", "brokenRules", "flaggedResearcherCount", "metricsFlagScope")

  val RequiredColumns: Seq[String] =
    PartitionColumns ++ Seq("exportRole", "windowed") ++ FlagColumns

  def role(includeProbabilisticMerges: Boolean): String =
    if includeProbabilisticMerges then "secondary-full" else "primary-refined"

  def roleColumn(m: Column): Column =
    when(m, lit("secondary-full")).otherwise(lit("primary-refined"))

  /** Flag source: `researcher_metrics` reduced to (researcherId, coreContractViolation,
    * brokenRules) plus the partition columns.
    */
  def flagsOf(metrics: DataFrame): DataFrame =
    metrics.select(
      (Seq(col("researcherId"), col("coreContractViolation"), col("brokenRules")) ++
        PartitionColumns.map(col))*
    )

  /** Rows that hold no researcher: all flags null, with the reason in `metricsFlagScope`. */
  def notApplicable(df: DataFrame, reason: String): DataFrame =
    df.withColumn("coreContractViolation", lit(null).cast(BooleanType))
      .withColumn("brokenRules", lit(null).cast(ArrayType(StringType)))
      .withColumn("flaggedResearcherCount", lit(null).cast(LongType))
      .withColumn("metricsFlagScope", lit(s"not applicable: $reason"))

  /** Rows of one researcher (`idCol`): the flags of that researcher in the row's mode and window. */
  def forResearcher(df: DataFrame, flags: DataFrame, idCol: String, scope: String): DataFrame =
    val f = flags.select(
      (Seq(
        col("researcherId").as("__fid"),
        col("coreContractViolation").as("__v"),
        col("brokenRules").as("__r")
      ) ++ PartitionColumns.map(c => col(c).as(s"__$c")))*
    )
    // Name-based condition: `df` and `flags` may come from the same table.
    val cond = PartitionColumns.map(c => col(c) === col(s"__$c")).reduce(_ && _) &&
      col(idCol) === col("__fid")
    df.join(f, cond, "left")
      .withColumn("coreContractViolation", col("__v"))
      .withColumn("brokenRules", col("__r"))
      .withColumn(
        "flaggedResearcherCount",
        when(col("__v").isNull, lit(null).cast(LongType)).otherwise(
          when(col("__v"), lit(1L)).otherwise(lit(0L))
        )
      )
      .withColumn(
        "metricsFlagScope",
        lit(s"$scope; null = no researcher_metrics row in this mode and window")
      )
      .drop(f.columns.toSeq*)

  /** Rows of two researchers (edges, path hops): flagged when either end is flagged. */
  def forPair(df: DataFrame, flags: DataFrame, a: String, b: String, scope: String): DataFrame =
    val withA = forResearcher(df, flags, a, scope)
      .withColumnRenamed("coreContractViolation", "__va")
      .withColumnRenamed("brokenRules", "__ra")
      .withColumnRenamed("flaggedResearcherCount", "__ca")
      .drop("metricsFlagScope")
    forResearcher(withA, flags, b, scope)
      .withColumn(
        "flaggedResearcherCount",
        when(
          col("__ca").isNull && col("flaggedResearcherCount").isNull,
          lit(null).cast(LongType)
        )
          .otherwise(
            coalesce(col("__ca"), lit(0L)) + coalesce(col("flaggedResearcherCount"), lit(0L))
          )
      )
      .withColumn(
        "coreContractViolation",
        when(col("flaggedResearcherCount").isNull, lit(null).cast(BooleanType))
          .otherwise(col("flaggedResearcherCount") > 0)
      )
      .withColumn(
        "brokenRules",
        when(col("flaggedResearcherCount").isNull, lit(null).cast(ArrayType(StringType)))
          .otherwise(
            array_sort(
              array_distinct(
                concat(
                  coalesce(col("__ra"), array().cast(ArrayType(StringType))),
                  coalesce(col("brokenRules"), array().cast(ArrayType(StringType)))
                )
              )
            )
          )
      )
      .drop("__va", "__ra", "__ca")

  /** Aggregate flags of a group of researchers (`members`: researcherId + `keys` + partitions),
    * joined to `df` on `keys` and the partition columns.
    */
  def forGroup(
      df: DataFrame,
      members: DataFrame,
      flags: DataFrame,
      keys: Seq[String],
      scope: String
  ): DataFrame =
    df.join(groupFlagCounts(members, flags, keys), keys ++ PartitionColumns, "left")
      .withColumn(
        "flaggedResearcherCount",
        when(coalesce(col("__withMetrics"), lit(0L)) === 0, lit(null).cast(LongType))
          .otherwise(col("flaggedResearcherCount"))
      )
      .withColumn(
        "coreContractViolation",
        when(col("flaggedResearcherCount").isNull, lit(null).cast(BooleanType))
          .otherwise(col("flaggedResearcherCount") > 0)
      )
      .withColumn(
        "brokenRules",
        when(col("flaggedResearcherCount").isNull, lit(null).cast(ArrayType(StringType)))
          .otherwise(col("brokenRules"))
      )
      .withColumn(
        "metricsFlagScope",
        lit(
          s"$scope; flags aggregated over the members' researcher_metrics rows in this mode and window, flagged rows included"
        )
      )
      .drop("__withMetrics")

  /** Per group (`keys` + partitions): flaggedResearcherCount, `__withMetrics` (members with a
    * metrics row) and the union of brokenRules.
    */
  def groupFlagCounts(members: DataFrame, flags: DataFrame, keys: Seq[String]): DataFrame =
    members
      .select((Seq("researcherId") ++ keys ++ PartitionColumns).map(col)*)
      .join(flags, Seq("researcherId") ++ PartitionColumns, "left")
      .groupBy((keys ++ PartitionColumns).map(col)*)
      .agg(
        sum(when(col("coreContractViolation"), 1L).otherwise(0L)).as("flaggedResearcherCount"),
        count(col("coreContractViolation")).as("__withMetrics"),
        array_sort(
          array_distinct(
            flatten(collect_list(coalesce(col("brokenRules"), array().cast(ArrayType(StringType)))))
          )
        ).as("brokenRules")
      )

  /** Flag columns of a group, ready to join on `keys` + partitions (used by the summaries). */
  def groupFlags(members: DataFrame, flags: DataFrame, keys: Seq[String]): DataFrame =
    groupFlagCounts(members, flags, keys)
      .withColumn(
        "flaggedResearcherCount",
        when(col("__withMetrics") === 0, lit(null).cast(LongType))
          .otherwise(col("flaggedResearcherCount"))
      )
      .withColumn(
        "coreContractViolation",
        when(col("flaggedResearcherCount").isNull, lit(null).cast(BooleanType))
          .otherwise(col("flaggedResearcherCount") > 0)
      )
      .withColumn(
        "brokenRules",
        when(col("flaggedResearcherCount").isNull, lit(null).cast(ArrayType(StringType)))
          .otherwise(col("brokenRules"))
      )
      .drop("__withMetrics")

  /** Export tables whose rows are sorted by their list key inside each written file, so a reader
    * of a URI fragment (`#edgeId=`, `#researcherId=`) finds one list as one contiguous run.
    */
  val SortedLists: Map[String, String] =
    Map("coauthor_supporting_work" -> "edgeId", "researcher_max_team_work" -> "researcherId")

  /** Sorts a [[SortedLists]] table by (partition columns, list key) within each Spark partition;
    * the partition-column prefix satisfies the writer's required ordering, so the key order is
    * kept in every file. Other tables are returned unchanged.
    */
  def sortForExport(name: String, df: DataFrame): DataFrame =
    SortedLists.get(name).fold(df)(k => df.sortWithinPartitions((PartitionColumns :+ k).map(col)*))

  /** The accepted fragment convention (human decision, Round 5a, option A), in the words of the
    * current core comments: `GraphEdge.CoauthorKeys` (Graph.scala) and
    * `ResearcherMetrics.maximumTeamWorksUri` (Bibliographic.scala).
    */
  def UriConvention: ujson.Obj = ujson.Obj(
    "status" -> "ACCEPTED (human decision, Round 5a, option A; sorting A')",
    "supportingWorksUri" -> ujson.Obj(
      "form" -> "<target>/<role>/coauthor_supporting_work/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#edgeId=<id>",
      "rule" -> "a dataset partition URI plus an #edgeId=<id> fragment. The partition is per window; the rows of that partition matching the fragment are the list, and their count equals jointPublicationCount. A reader that ignores the fragment would read every list in the window; the count rule is the guard.",
      "coreSource" -> "modules/core/src/main/scala/scholarchain/core/model/Graph.scala, GraphEdge.CoauthorKeys",
      "usedBy" -> ujson.Arr("coauthor_edge.supportingWorksUri", "path_hop.supportingWorksUri")
    ),
    "maximumTeamWorksUri" -> ujson.Obj(
      "form" -> "<target>/<role>/researcher_max_team_work/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#researcherId=<id>",
      "rule" -> "a dataset partition URI plus a #researcherId=<id> fragment; the partition is per window. The rows of that partition matching the fragment are the list, and their count equals maximumTeamWorkCount. Present exactly when maximumTeamWorkCount > 0.",
      "coreSource" -> "modules/core/src/main/scala/scholarchain/core/model/Bibliographic.scala, ResearcherMetrics.maximumTeamWorksUri",
      "usedBy" -> ujson.Arr("researcher_metrics.maximumTeamWorksUri")
    ),
    "checkedBy" -> ujson.Arr("export-supporting-work-count", "export-maximum-team-count"),
    "sorting" -> "coauthor_supporting_work is sorted by edgeId and researcher_max_team_work by researcherId inside every written file; a list is not guaranteed to lie in one file",
    "inputValuesKept" -> ujson.Arr(
      "coauthor_edge.inputSupportingWorksUri",
      "researcher_metrics.inputMaximumTeamWorksUri"
    )
  )

  /** Loader rules (human decisions, Round 5a and 5b), carried by every load manifest. */
  def LoaderRules: ujson.Arr = ujson.Arr(
    "windowed=false means no window: load the record with window None. Its windowStart/windowEnd (the baseline 1000-2027) only say where it is filed, and its edge ID is core StableIds.graphEdgeId(type, from, to, None, None) (checked: export-unwindowed-edge-id).",
    "Load the primary role (primary-refined) only, or load the two roles into separate stores or graphs.",
    "A mode property alone is not enough: the same node or edge ID (for example a researcherId or a COAUTHORED_WITH edgeId) exists in both roles with different values, and one ID can hold only one value in a store keyed by ID.",
    "A reader that follows supportingWorksUri or maximumTeamWorksUri filters the partition by the fragment key, checks that the row count equals jointPublicationCount or maximumTeamWorkCount of the owning row, and rejects the list if not."
  )

  /** Missing required export columns of `columns`. */
  def missingRequired(columns: Seq[String]): Seq[String] =
    RequiredColumns.filterNot(columns.contains)

  /** `<base>/<table>/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#<key>=<value>`:
    * the convention Round 1 uses for `supportingWorksUri` (see PHASE6-ROUND4-SCHEMAS.md, flagged for
    * storage-engineer review).
    */
  def fragmentUri(base: Column, table: String, key: String, value: Column): Column =
    concat(
      base,
      lit(s"/$table/includeProbabilisticMerges="),
      col("includeProbabilisticMerges").cast(StringType),
      lit("/windowStart="),
      col("windowStart").cast(StringType),
      lit("/windowEnd="),
      col("windowEnd").cast(StringType),
      lit(s"#$key="),
      value
    )

  /** Rows of an edge export (`low`, `high` researcher IDs and `edgeId` + partitions) that are not
    * coauthor edges of the same mode and window. A possible-same pair is never a coauthor edge
    * unless the two researchers also coauthored, so any such row is a possible-same (or other
    * non-coauthor) link exported as an edge.
    */
  def nonCoauthorEdges(exported: DataFrame, coauthor: DataFrame): DataFrame =
    exported
      .select((Seq("lowResearcherId", "highResearcherId", "edgeId") ++ PartitionColumns).map(col)*)
      .join(
        coauthor.select((Seq("edgeId") ++ PartitionColumns).map(col)*),
        Seq("edgeId") ++ PartitionColumns,
        "left_anti"
      )

  /** Exported coauthor edges whose pair is a possible-same pair of the mode and not a coauthor
    * pair in the input edges.
    */
  def possibleSameAsEdges(
      exported: DataFrame,
      coauthor: DataFrame,
      possibleSame: DataFrame
  ): DataFrame =
    nonCoauthorEdges(exported, coauthor).join(
      possibleSame.select("lowResearcherId", "highResearcherId", "includeProbabilisticMerges"),
      Seq("lowResearcherId", "highResearcherId", "includeProbabilisticMerges")
    )
