package scholarchain.spark.phase6

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Job 1: canonical Work, Researcher, AUTHORED, Venue, Topic, Institution tables and their edges.
  *
  * Canonical Work IDs come from Phase 5's `work-clusters.tsv.gz`: one canonical work per work
  * cluster, identified by the smallest member `work:` ID. A work cluster already holds (a) every
  * source record that shares one DOI-anchored work ID (resolved by identity in Hadoop, not by a
  * decision) and (b) the accepted work pairs that Phase 5 merged. Accepted work pairs are used only
  * to cross-check that membership (see the runner's invariants).
  */
object CanonicalGraph:

  /** One row per member `work:` ID: workId, phase5WorkClusterId, canonicalWorkId. */
  def workMembers(workClusters: DataFrame): DataFrame =
    workClusters
      .select(col("work_id").as("workId"), col("cluster_id").as("phase5WorkClusterId"))
      .distinct()
      .withColumn(
        "canonicalWorkId",
        min(col("workId"))
          .over(org.apache.spark.sql.expressions.Window.partitionBy("phase5WorkClusterId"))
      )

  /** Canonical Work nodes (mode independent). `works` has [[Inputs.WorkSchema]]. The year is the
    * earliest year among the member source records, null when none has one; `years` keeps every
    * distinct year so a disagreement stays visible.
    */
  def canonicalWorks(works: DataFrame, members: DataFrame): DataFrame =
    // Inner join: a work record outside work-clusters is counted as an invariant violation by the
    // runner (it was 0 when this was written).
    works
      .join(members, Seq("workId"))
      .groupBy("canonicalWorkId", "phase5WorkClusterId")
      .agg(
        sort_array(collect_set(col("workId"))).as("memberWorkIds"),
        sort_array(collect_list(struct(col("workId"), col("source"), col("sourceWorkKey"))))
          .as("sourceRecords"),
        count(lit(1)).as("sourceRecordCount"),
        min(struct(col("workId"), col("source"), col("sourceWorkKey"), col("title")))
          .getField("title")
          .as("title"),
        sort_array(collect_set(col("doi"))).as("dois"),
        sort_array(collect_set(col("year"))).as("years"),
        sort_array(collect_set(col("venueId"))).as("venueIds"),
        array_sort(array_distinct(flatten(collect_list(col("topicIds"))))).as("topicIds"),
        sort_array(collect_set(col("source"))).as("sources")
      )
      .withColumn("year", array_min(col("years")))
      .withColumn("yearConflict", size(col("years")) > 1)
      .withColumnRenamed("canonicalWorkId", "workId")

  /** Every mention mapped to its researcher (`RESOLVES_TO`), with its source slot. */
  def mentionResearchers(assigned: DataFrame, mentions: DataFrame): DataFrame =
    mentions
      .select(
        "mentionId",
        "workId",
        "source",
        "sourceWorkKey",
        "position",
        "rawName",
        "orcid",
        "sourceAuthorKey"
      )
      .join(
        assigned
          .select("mentionId", "researcherId", "phase5ClusterId", "refinedKey", "componentSize"),
        Seq("mentionId"),
        "left"
      )
      .withColumn(
        "edgeId",
        when(
          col("researcherId").isNotNull,
          CoreIds.resolvesToEdgeId(col("mentionId"), col("researcherId"))
        )
      )
      .withColumn(
        "resolution",
        when(col("componentSize") === 1, lit("singleton")).otherwise(lit("merged"))
      )

  final case class Authored(edges: DataFrame, quarantine: DataFrame)

  /** AUTHORED edges, one per (researcher, canonical work), from `authorPapers`
    * ([[Inputs.AuthorPaperSchema]]). A row whose mention has no researcher or whose work has no
    * canonical work is quarantined with a reason, never dropped.
    */
  def authored(
      authorPapers: DataFrame,
      mentionMap: DataFrame,
      members: DataFrame,
      works: DataFrame
  ): Authored =
    val joined = authorPapers
      .select(
        col("mentionId"),
        col("workId").as("sourceWorkId"),
        col("source"),
        col("sourceWorkKey"),
        col("position")
      )
      .join(mentionMap.select("mentionId", "researcherId"), Seq("mentionId"), "left")
      .join(
        members.select(col("workId").as("sourceWorkId"), col("canonicalWorkId")),
        Seq("sourceWorkId"),
        "left"
      )
      .join(
        works.select(col("workId").as("canonicalWorkId"), col("year"), lit(true).as("workExists")),
        Seq("canonicalWorkId"),
        "left"
      )
    val reason =
      when(
        col("researcherId").isNull && col("canonicalWorkId").isNull,
        lit("missing-researcher-and-work")
      )
        .when(col("researcherId").isNull, lit("missing-researcher"))
        .when(col("canonicalWorkId").isNull || col("workExists").isNull, lit("missing-work"))
    val tagged = joined.withColumn("quarantineReason", reason)
    val ok = tagged.where(col("quarantineReason").isNull)
    val edges = ok
      .groupBy(col("researcherId"), col("canonicalWorkId").as("workId"))
      .agg(
        first(col("year")).as("year"),
        sort_array(collect_list(col("mentionId"))).as("mentionIds"),
        count(lit(1)).as("mentionCount"),
        sort_array(
          collect_list(
            struct(col("source"), col("sourceWorkKey"), col("position"), col("mentionId"))
          )
        ).as("slots"),
        countDistinct(col("source"), col("sourceWorkKey")).as("sourceRecordCount"),
        min(col("position")).as("minPosition")
      )
      .withColumn("multipleSlotsOnOneSourceRecord", col("mentionCount") > col("sourceRecordCount"))
      .withColumn("edgeId", CoreIds.authoredEdgeId(col("researcherId"), col("workId")))
    Authored(edges, tagged.where(col("quarantineReason").isNotNull))

  /** Per canonical work: author counts for Round 2, from AUTHORED and the J07 teams. */
  def workTeamStats(authoredEdges: DataFrame, teams: DataFrame, members: DataFrame): DataFrame =
    val bySource = teams
      .join(members.select("workId", "canonicalWorkId"), Seq("workId"))
      .groupBy(col("canonicalWorkId").as("workId"))
      .agg(
        max(col("teamSize")).as("maxSourceTeamSize"),
        sum(col("teamSize")).as("mentionCount"),
        count(lit(1)).as("teamRecordCount")
      )
    val byResearcher = authoredEdges
      .groupBy("workId")
      .agg(count(lit(1)).as("distinctResearcherCount"))
    bySource
      .join(byResearcher, Seq("workId"), "left")
      .withColumn("distinctResearcherCount", coalesce(col("distinctResearcherCount"), lit(0L)))
      .withColumn(
        "researchersExceedLargestSourceTeam",
        col("distinctResearcherCount") > col("maxSourceTeamSize")
      )

  /** Researcher nodes. `mentionMap` from [[mentionResearchers]], `assigned` from
    * [[RefinedClustering.refine]].
    */
  def researchers(
      assigned: DataFrame,
      authoredEdges: DataFrame,
      affiliations: DataFrame
  ): DataFrame =
    val base = assigned
      .groupBy("researcherId")
      .agg(
        countDistinct(col("refinedKey")).as("componentCount"),
        first(col("refinedKey")).as("refinedKey"),
        countDistinct(col("phase5ClusterId")).as("phase5ClusterCount"),
        first(col("phase5ClusterId")).as("phase5ClusterId"),
        first(col("anchorKind")).as("anchorKind"),
        first(col("anchorSource")).as("anchorSource"),
        first(col("anchorKey")).as("anchorKey"),
        first(col("displayName")).as("displayName"),
        count(lit(1)).as("mentionCount"),
        sort_array(collect_list(col("mentionId"))).as("mentionIds"),
        max(col("componentsSharingAnchor")).as("componentsSharingAnchor"),
        sum(col("invalidAnchorCount")).as("invalidAnchorCount")
      )
      .withColumn("orcid", when(col("anchorKind") === "orcid", col("anchorKey")))
    val works = authoredEdges
      .groupBy("researcherId")
      .agg(count(lit(1)).as("workCount"), count(col("year")).as("datedWorkCount"))
    val inst = affiliations
      .groupBy("researcherId")
      .agg(sort_array(collect_set(col("institutionId"))).as("institutionIds"))
    base
      .join(works, Seq("researcherId"), "left")
      .join(inst, Seq("researcherId"), "left")
      .withColumn("workCount", coalesce(col("workCount"), lit(0L)))
      .withColumn("datedWorkCount", coalesce(col("datedWorkCount"), lit(0L)))
      .withColumn("institutionIds", coalesce(col("institutionIds"), array().cast("array<string>")))

  final case class Edges(edges: DataFrame, quarantine: DataFrame)

  /** PUBLISHED_IN (work -> venue). A venue ID that is not a Venue node is quarantined. */
  def publishedIn(works: DataFrame, venues: DataFrame): Edges =
    val e = works
      .select(col("workId"), explode(col("venueIds")).as("venueId"))
      .join(venues.select(col("venueId"), lit(true).as("venueExists")), Seq("venueId"), "left")
    Edges(
      e.where(col("venueExists").isNotNull)
        .select(col("workId"), col("venueId"))
        .withColumn("edgeId", CoreIds.publishedInEdgeId(col("workId"), col("venueId"))),
      e.where(col("venueExists").isNull)
        .select(col("workId"), col("venueId"), lit("missing-venue").as("quarantineReason"))
    )

  /** HAS_TOPIC (work -> topic). A topic ID that is not a Topic node is quarantined. */
  def hasTopic(works: DataFrame, topics: DataFrame): Edges =
    val e = works
      .select(col("workId"), explode(col("topicIds")).as("topicId"))
      .join(topics.select(col("topicId"), lit(true).as("topicExists")), Seq("topicId"), "left")
    Edges(
      e.where(col("topicExists").isNotNull)
        .select(col("workId"), col("topicId"))
        .withColumn("edgeId", CoreIds.hasTopicEdgeId(col("workId"), col("topicId"))),
      e.where(col("topicExists").isNull)
        .select(col("workId"), col("topicId"), lit("missing-topic").as("quarantineReason"))
    )

  /** AFFILIATED_WITH (researcher -> institution) from source-stated mention-institution links. */
  def affiliatedWith(
      mentionInstitutions: DataFrame,
      mentionMap: DataFrame,
      institutions: DataFrame
  ): Edges =
    val e = mentionInstitutions
      .select("mentionId", "institutionId")
      .join(mentionMap.select("mentionId", "researcherId"), Seq("mentionId"), "left")
      .join(
        institutions.select(col("institutionId"), lit(true).as("institutionExists")),
        Seq("institutionId"),
        "left"
      )
      .withColumn(
        "quarantineReason",
        when(col("researcherId").isNull, lit("missing-researcher"))
          .when(col("institutionExists").isNull, lit("missing-institution"))
      )
    Edges(
      e.where(col("quarantineReason").isNull)
        .groupBy("researcherId", "institutionId")
        .agg(sort_array(collect_list(col("mentionId"))).as("mentionIds"))
        .withColumn(
          "edgeId",
          CoreIds.affiliatedWithEdgeId(col("researcherId"), col("institutionId"))
        ),
      e.where(col("quarantineReason").isNotNull)
        .select("mentionId", "institutionId", "quarantineReason")
    )
