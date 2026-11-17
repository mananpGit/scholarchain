package scholarchain.spark.phase6

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import scholarchain.spark.phase6.Summaries.*

/** Job 10 summary tables. Every builder takes prepared inputs (already restricted to the computed
  * tables and source records named in the source columns) and returns rows with the partition
  * columns, `facts`, `summary`, `sourceColumns` and the metrics-flag columns where they are known.
  */
object SummaryTables:
  val R1 = "round-1"
  val R2 = "round-2-flagged"
  val R3 = "round-3"
  private val Parts = ExportLayout.PartitionColumns
  private def parts = Parts.map(col)
  private def window: Column =
    concat(col("windowStart").cast("string"), lit("-"), col("windowEnd").cast("string"))
  private def mode = modeLabel(col("includeProbabilisticMerges"))

  /** Smallest community size presented as a group. Singleton communities (a researcher whose own
    * label won) are not groups and get no community summary.
    */
  val MinGroupSize = 2L

  /** Top `k` names per key by `n` descending, then name: `keys..., names array<string>`. */
  def topNames(df: DataFrame, keys: Seq[String], name: String, n: String, k: Int): DataFrame =
    df.withColumn(
      "__rank",
      row_number().over(Window.partitionBy(keys.map(col)*).orderBy(col(n).desc, col(name).asc))
    ).where(col("__rank") <= k)
      .groupBy(keys.map(col)*)
      .agg(
        transform(
          array_sort(collect_list(struct(col("__rank"), col(name)))),
          x => x.getField(name)
        ).as("names")
      )

  /** `metrics`: researcher_metrics rows (with flags). `names`: researcherId,
    * includeProbabilisticMerges, displayName, orcid. `community`: researcherId, communityId,
    * communitySize + partitions. `bridge`: researcherId, participationCoefficient + partitions.
    * `institutions`: researcherId, includeProbabilisticMerges, names. `topics`: researcherId +
    * partitions, names.
    */
  def researcher(
      metrics: DataFrame,
      names: DataFrame,
      community: DataFrame,
      bridge: DataFrame,
      institutions: DataFrame,
      topics: DataFrame
  ): DataFrame =
    val m = "researcher_metrics"
    val j = metrics
      .join(names, Seq("researcherId", "includeProbabilisticMerges"), "left")
      .join(community, Seq("researcherId") ++ Parts, "left")
      .join(bridge, Seq("researcherId") ++ Parts, "left")
      .join(
        institutions.withColumnRenamed("names", "institutionNames"),
        Seq("researcherId", "includeProbabilisticMerges"),
        "left"
      )
      .join(topics.withColumnRenamed("names", "topicNames"), Seq("researcherId") ++ Parts, "left")
    val facts = Seq(
      Fact("researcherId", col("researcherId"), Seq(s"$R2.$m.researcherId")),
      Fact("displayName", col("displayName"), Seq(s"$R1.researcher.displayName")),
      Fact("window", window, Seq(s"$R2.$m.windowStart", s"$R2.$m.windowEnd")),
      Fact("mode", mode, Seq(s"$R2.$m.includeProbabilisticMerges")),
      Fact("publicationCount", col("publicationCount"), Seq(s"$R2.$m.publicationCount")),
      Fact(
        "distinctCoauthorCount",
        col("distinctCoauthorCount"),
        Seq(s"$R2.$m.distinctCoauthorCount")
      ),
      Fact(
        "totalCoauthorOccurrences",
        col("totalCoauthorOccurrences"),
        Seq(s"$R2.$m.totalCoauthorOccurrences")
      ),
      Fact(
        "averageCoauthorsPerPaper",
        decimal(col("averageCoauthorsPerPaper")),
        Seq(s"$R2.$m.averageCoauthorsPerPaper")
      ),
      Fact(
        "maximumCoauthorsOnOnePaper",
        col("maximumCoauthorsOnOnePaper"),
        Seq(s"$R2.$m.maximumCoauthorsOnOnePaper")
      ),
      Fact("weightedDegree", decimal(col("weightedDegree")), Seq(s"$R2.$m.weightedDegree")),
      Fact("componentSize", col("componentSize"), Seq(s"$R2.$m.componentSize")),
      Fact("coreness", col("coreness"), Seq(s"$R2.$m.coreness")),
      Fact(
        "community",
        when(
          col("communitySize") >= MinGroupSize,
          concat(
            lit("approximate community "),
            col("communityId"),
            lit(" of "),
            col("communitySize").cast("string"),
            lit(" researchers (label propagation, algorithm-dependent)")
          )
        ).when(col("communitySize").isNotNull, lit("no multi-member community (own label kept)")),
        Seq(s"$R3.researcher_community.communityId", s"$R3.researcher_community.communitySize")
      ),
      Fact(
        "participationCoefficient",
        decimal(col("participationCoefficient")),
        Seq(s"$R3.researcher_bridge.participationCoefficient")
      ),
      Fact("orcid", col("orcid"), Seq(s"$R1.researcher.orcid")),
      Fact(
        "institutions",
        listOrNotAvailable(col("institutionNames")),
        Seq(s"$R1.researcher.institutionIds", s"$R1.institution.name")
      ),
      Fact(
        "topics",
        listOrNotAvailable(col("topicNames")),
        Seq(
          s"$R1.authored.workId",
          s"$R1.work.year",
          s"$R1.work.topicIds",
          s"$R1.topic.name"
        )
      ),
      Fact(
        "coreContract",
        when(
          col("coreContractViolation"),
          concat(lit("flagged ("), array_join(col("brokenRules"), "; "), lit(")"))
        ).otherwise(lit("not flagged")),
        Seq(s"$R2.$m.coreContractViolation", s"$R2.$m.brokenRules")
      )
    )
    val template = Seq(
      Value("displayName"),
      Words(" ("),
      Value("researcherId"),
      Words("), window "),
      Value("window"),
      Words(", "),
      Value("mode"),
      Words(": "),
      Counted("publicationCount", "publication", "publications"),
      Words("; "),
      Counted("distinctCoauthorCount", "distinct coauthor", "distinct coauthors"),
      Words(" (coauthor edges in the window); "),
      Counted("totalCoauthorOccurrences", "coauthor occurrence", "coauthor occurrences"),
      Words(" by team size (average "),
      Value("averageCoauthorsPerPaper"),
      Words(" per publication, maximum "),
      Value("maximumCoauthorsOnOnePaper"),
      Words(" on one publication); weighted degree "),
      Value("weightedDegree"),
      Words("; connected component of "),
      Counted("componentSize", "researcher", "researchers"),
      Words("; coreness "),
      Value("coreness"),
      Words("; community: "),
      Value("community"),
      Words("; participation coefficient "),
      Value("participationCoefficient"),
      Words("; ORCID: "),
      Value("orcid"),
      Words("; institutions: "),
      Value("institutions"),
      Words("; topics: "),
      Value("topics"),
      Words("; core-contract check of these metrics: "),
      Value("coreContract"),
      Words(".")
    )
    j.select(
      (Seq(col("researcherId")) ++ build(facts, template) ++ Seq(
        col("coreContractViolation"),
        col("brokenRules"),
        when(col("coreContractViolation"), lit(1L)).otherwise(lit(0L)).as("flaggedResearcherCount"),
        lit("the researcher's researcher_metrics row in this mode and window (flagged rows kept)")
          .as("metricsFlagScope")
      ) ++ parts)*
    )

  /** `community`: Round 3 community rows. Only communities of [[MinGroupSize]] or more members get a
    * summary. `componentSizes`: componentId, componentSize + partitions. `crossEdges`:
    * communityId, crossCommunityEdges + partitions. `members`, `topics`, `institutions`:
    * communityId + partitions, names. `flags`: communityId + partitions, flaggedResearcherCount,
    * brokenRules, coreContractViolation.
    */
  def community(
      community: DataFrame,
      componentSizes: DataFrame,
      crossEdges: DataFrame,
      members: DataFrame,
      topics: DataFrame,
      institutions: DataFrame,
      flags: DataFrame
  ): DataFrame =
    val c = "community"
    val keys = Seq("communityId") ++ Parts
    val j = community
      .where(col("communitySize") >= MinGroupSize)
      .join(componentSizes, Seq("componentId") ++ Parts, "left")
      .join(crossEdges, keys, "left")
      .join(members.withColumnRenamed("names", "memberNames"), keys, "left")
      .join(topics.withColumnRenamed("names", "topicNames"), keys, "left")
      .join(institutions.withColumnRenamed("names", "institutionNames"), keys, "left")
      .join(flags, keys, "left")
    val facts = Seq(
      Fact("communityId", col("communityId"), Seq(s"$R3.$c.communityId")),
      Fact("window", window, Seq(s"$R3.$c.windowStart", s"$R3.$c.windowEnd")),
      Fact("mode", mode, Seq(s"$R3.$c.includeProbabilisticMerges")),
      Fact("communitySize", col("communitySize"), Seq(s"$R3.$c.communitySize")),
      Fact("internalEdgeCount", col("internalEdgeCount"), Seq(s"$R3.$c.internalEdgeCount")),
      Fact(
        "crossCommunityEdges",
        coalesce(col("crossCommunityEdges"), lit(0L)),
        Seq(s"$R3.cross_community_edge.lowCommunityId", s"$R3.cross_community_edge.highCommunityId")
      ),
      Fact("componentId", col("componentId"), Seq(s"$R3.$c.componentId")),
      Fact("componentSize", col("componentSize"), Seq(s"$R2.component.componentSize")),
      Fact(
        "members",
        listOrNotAvailable(col("memberNames")),
        Seq(
          s"$R3.researcher_community.communityId",
          s"$R2.researcher_metrics.weightedDegree",
          s"$R1.researcher.displayName"
        )
      ),
      Fact(
        "flaggedMembers",
        col("flaggedResearcherCount"),
        Seq(
          s"$R3.researcher_community.communityId",
          s"$R2.researcher_metrics.coreContractViolation"
        )
      ),
      Fact(
        "topics",
        listOrNotAvailable(col("topicNames")),
        Seq(
          s"$R3.researcher_community.communityId",
          s"$R1.authored.workId",
          s"$R1.work.year",
          s"$R1.work.topicIds",
          s"$R1.topic.name"
        )
      ),
      Fact(
        "institutions",
        listOrNotAvailable(col("institutionNames")),
        Seq(
          s"$R3.researcher_community.communityId",
          s"$R1.researcher.institutionIds",
          s"$R1.institution.name"
        )
      )
    )
    val template = Seq(
      Words(
        "Approximate community (label propagation; membership and the number of communities depend on the algorithm and are not exact) "
      ),
      Value("communityId"),
      Words(", window "),
      Value("window"),
      Words(", "),
      Value("mode"),
      Words(": "),
      Counted("communitySize", "researcher", "researchers"),
      Words("; "),
      Counted("internalEdgeCount", "coauthor edge inside", "coauthor edges inside"),
      Words("; "),
      Counted(
        "crossCommunityEdges",
        "coauthor edge to other communities",
        "coauthor edges to other communities"
      ),
      Words("; inside connected component "),
      Value("componentId"),
      Words(" of "),
      Counted("componentSize", "researcher", "researchers"),
      Words("; most connected members by weighted degree: "),
      Value("members"),
      Words("; members whose metrics are core-contract-flagged: "),
      Value("flaggedMembers"),
      Words("; most frequent topics of the members' works: "),
      Value("topics"),
      Words("; most frequent institutions: "),
      Value("institutions"),
      Words(".")
    )
    j.select(
      (Seq(col("communityId"), col("communitySize")) ++ build(facts, template) ++ Seq(
        col("coreContractViolation"),
        col("brokenRules"),
        col("flaggedResearcherCount"),
        lit(
          "members' researcher_metrics rows in this mode and window; flagged rows included in the community"
        ).as("metricsFlagScope")
      ) ++ parts)*
    )

  /** `work`: Round 1 work rows tagged with the (baseline) window. `venues`, `topics`, `authors`:
    * workId, includeProbabilisticMerges, names.
    */
  def paper(work: DataFrame, venues: DataFrame, topics: DataFrame, authors: DataFrame): DataFrame =
    val w = "work"
    val j = work
      .join(
        venues.withColumnRenamed("names", "venueNames"),
        Seq("workId", "includeProbabilisticMerges"),
        "left"
      )
      .join(
        topics.withColumnRenamed("names", "topicNames"),
        Seq("workId", "includeProbabilisticMerges"),
        "left"
      )
      .join(
        authors.withColumnRenamed("names", "authorNames"),
        Seq("workId", "includeProbabilisticMerges"),
        "left"
      )
    val facts = Seq(
      Fact("workId", col("workId"), Seq(s"$R1.$w.workId")),
      Fact("title", col("title"), Seq(s"$R1.$w.title")),
      Fact("year", col("year"), Seq(s"$R1.$w.year")),
      Fact("mode", mode, Seq(s"$R1.$w.includeProbabilisticMerges")),
      Fact(
        "venues",
        listOrNotAvailable(col("venueNames")),
        Seq(s"$R1.$w.venueIds", s"$R1.venue.name")
      ),
      Fact(
        "topics",
        listOrNotAvailable(col("topicNames")),
        Seq(s"$R1.$w.topicIds", s"$R1.topic.name")
      ),
      Fact("dois", listOrNotAvailable(col("dois")), Seq(s"$R1.$w.dois")),
      Fact("sources", listOrNotAvailable(col("sources")), Seq(s"$R1.$w.sources")),
      Fact(
        "distinctResearcherCount",
        col("distinctResearcherCount"),
        Seq(s"$R1.$w.distinctResearcherCount")
      ),
      Fact("maxSourceTeamSize", col("maxSourceTeamSize"), Seq(s"$R1.$w.maxSourceTeamSize")),
      Fact(
        "teamSizeNote",
        when(
          col("researchersExceedLargestSourceTeam"),
          lit(
            "more resolved researchers than the largest source team (unmerged cross-source mentions)"
          )
        ).when(
          col("researchersExceedLargestSourceTeam").isNotNull,
          lit("resolved researchers do not exceed the largest source team")
        ),
        Seq(s"$R1.$w.researchersExceedLargestSourceTeam")
      ),
      Fact(
        "authors",
        listOrNotAvailable(col("authorNames")),
        Seq(
          s"$R1.authored.minPosition",
          s"$R1.authored.researcherId",
          s"$R1.researcher.displayName"
        )
      )
    )
    val template = Seq(
      Value("title"),
      Words(" ("),
      Value("year"),
      Words("; "),
      Value("workId"),
      Words("), "),
      Value("mode"),
      Words(": venue: "),
      Value("venues"),
      Words("; topics: "),
      Value("topics"),
      Words("; DOI: "),
      Value("dois"),
      Words("; sources: "),
      Value("sources"),
      Words("; "),
      Counted("distinctResearcherCount", "resolved researcher", "resolved researchers"),
      Words("; largest source team "),
      Value("maxSourceTeamSize"),
      Words(" (the team size used by the metrics); "),
      Value("teamSizeNote"),
      Words("; first authors by position: "),
      Value("authors"),
      Words(".")
    )
    j.select((Seq(col("workId")) ++ build(facts, template) ++ parts)*)

  /** `topic`: Round 1 topic rows crossed with modes and tagged with the (baseline) window.
    * `stats`: topicId, includeProbabilisticMerges, workCount, researcherCount, firstYear, lastYear.
    * `parents`: topicId, parentName.
    */
  def topic(topic: DataFrame, stats: DataFrame, parents: DataFrame): DataFrame =
    val t = "topic"
    val j = topic
      .join(stats, Seq("topicId", "includeProbabilisticMerges"), "left")
      .join(parents, Seq("topicId"), "left")
    val facts = Seq(
      Fact("topicId", col("topicId"), Seq(s"$R1.$t.topicId")),
      Fact("name", col("name"), Seq(s"$R1.$t.name")),
      Fact("source", col("source"), Seq(s"$R1.$t.source")),
      Fact("parent", col("parentName"), Seq(s"$R1.$t.parentTopicId", s"$R1.$t.name")),
      Fact("mode", mode, Seq(s"$R1.work.includeProbabilisticMerges")),
      Fact("workCount", coalesce(col("workCount"), lit(0L)), Seq(s"$R1.work.topicIds")),
      Fact(
        "researcherCount",
        coalesce(col("researcherCount"), lit(0L)),
        Seq(s"$R1.work.topicIds", s"$R1.authored.researcherId")
      ),
      Fact("firstYear", col("firstYear"), Seq(s"$R1.work.topicIds", s"$R1.work.year")),
      Fact("lastYear", col("lastYear"), Seq(s"$R1.work.topicIds", s"$R1.work.year"))
    )
    val template = Seq(
      Words("Topic "),
      Value("name"),
      Words(" ("),
      Value("topicId"),
      Words(", source "),
      Value("source"),
      Words(", parent topic: "),
      Value("parent"),
      Words("), "),
      Value("mode"),
      Words(": "),
      Counted("workCount", "canonical work carries this topic", "canonical works carry this topic"),
      Words("; "),
      Counted("researcherCount", "researcher authored", "researchers authored"),
      // "it" refers to the single work, "them" to several (or none).
      Computed(
        when(coalesce(col("workCount"), lit(0L)) === 1, lit(" it")).otherwise(lit(" them"))
      ),
      Words("; years "),
      Value("firstYear"),
      Words(" to "),
      Value("lastYear"),
      Words(
        ". Topic data covers only works whose source records list topics; a work without a topic is not evidence that it lacks one."
      )
    )
    j.select((Seq(col("topicId")) ++ build(facts, template) ++ parts)*)

  /** `pairs`: Round 3 benchmark_pair rows. `hops`: pairId + partitions, hopIndex,
    * fromResearcherId, toResearcherId, fromName, toName, edgeId, supportingWorkCount,
    * firstWorkId, firstWorkTitle, firstWorkYear. `names`: researcherId, includeProbabilisticMerges,
    * displayName.
    */
  def path(pairs: DataFrame, hops: DataFrame, names: DataFrame): DataFrame =
    val b = "benchmark_pair"
    val h = "path_hop"
    val hopList = hops
      .groupBy((Seq("pairId") ++ Parts).map(col)*)
      .agg(
        array_sort(
          collect_list(
            struct(
              col("hopIndex"),
              col("fromResearcherId"),
              col("toResearcherId"),
              col("fromName"),
              col("toName"),
              col("edgeId"),
              col("supportingWorkCount"),
              col("firstWorkId"),
              col("firstWorkTitle"),
              col("firstWorkYear")
            )
          )
        ).as("hops")
      )
    def name(as: String) = names.select(
      col("researcherId").as(as),
      col("includeProbabilisticMerges"),
      col("displayName").as(s"${as}Name")
    )
    val j = pairs
      .join(name("source"), Seq("source", "includeProbabilisticMerges"), "left")
      .join(name("target"), Seq("target", "includeProbabilisticMerges"), "left")
      .join(hopList, Seq("pairId") ++ Parts, "left")
    def hf(n: String, v: Column => Column, src: String*) =
      (x: Column) =>
        struct(
          concat(lit("hop"), x.getField("hopIndex").cast("string"), lit(s".$n")).as("name"),
          coalesce(v(x).cast("string"), lit(NotAvailable)).as("value"),
          array(src.map(lit)*).as("sourceColumns")
        )
    val hopFactFns = Seq(
      hf("from", _.getField("fromResearcherId"), s"$R3.$h.fromResearcherId"),
      hf("fromName", _.getField("fromName"), s"$R1.researcher.displayName"),
      hf("to", _.getField("toResearcherId"), s"$R3.$h.toResearcherId"),
      hf("toName", _.getField("toName"), s"$R1.researcher.displayName"),
      hf("edgeId", _.getField("edgeId"), s"$R3.$h.edgeId"),
      hf("supportingWorkCount", _.getField("supportingWorkCount"), s"$R3.$h.supportingWorkCount"),
      hf("firstWorkId", _.getField("firstWorkId"), s"$R3.$h.supportingWorkIds", s"$R1.work.year"),
      hf("firstWorkTitle", _.getField("firstWorkTitle"), s"$R1.work.title"),
      hf("firstWorkYear", _.getField("firstWorkYear"), s"$R1.work.year")
    )
    val hopFacts = flatten(
      transform(
        coalesce(col("hops"), array().cast(hopList.schema("hops").dataType)),
        x => array(hopFactFns.map(_(x))*)
      )
    )
    val hopText = array_join(
      transform(
        coalesce(col("hops"), array().cast(hopList.schema("hops").dataType)),
        x =>
          concat(
            coalesce(x.getField("fromName"), lit(NotAvailable)),
            lit(" ("),
            x.getField("fromResearcherId"),
            lit(") to "),
            coalesce(x.getField("toName"), lit(NotAvailable)),
            lit(" ("),
            x.getField("toResearcherId"),
            lit(") via coauthor edge "),
            x.getField("edgeId"),
            lit(" with "),
            counted(x.getField("supportingWorkCount"), "supporting work", "supporting works"),
            lit(" in the window, earliest "),
            coalesce(x.getField("firstWorkTitle"), lit(NotAvailable)),
            lit(" ("),
            coalesce(x.getField("firstWorkYear").cast("string"), lit(NotAvailable)),
            lit("; "),
            coalesce(x.getField("firstWorkId"), lit(NotAvailable)),
            lit(")")
          )
      ),
      " | "
    )
    val found = col("status") === "path-found"
    val facts = Seq(
      Fact("pairId", col("pairId"), Seq(s"$R3.$b.pairId")),
      Fact("kind", col("kind"), Seq(s"$R3.$b.kind")),
      Fact("window", window, Seq(s"$R3.$b.windowStart", s"$R3.$b.windowEnd")),
      Fact("mode", mode, Seq(s"$R3.$b.includeProbabilisticMerges")),
      Fact("source", col("source"), Seq(s"$R3.$b.source")),
      Fact("sourceName", col("sourceName"), Seq(s"$R1.researcher.displayName")),
      Fact("target", col("target"), Seq(s"$R3.$b.target")),
      Fact("targetName", col("targetName"), Seq(s"$R1.researcher.displayName")),
      Fact("status", col("status"), Seq(s"$R3.$b.status")),
      Fact("length", col("length"), Seq(s"$R3.$b.length")),
      Fact("sourceComponentId", col("sourceComponentId"), Seq(s"$R3.$b.sourceComponentId")),
      Fact("targetComponentId", col("targetComponentId"), Seq(s"$R3.$b.targetComponentId"))
    )
    val outcome = when(
      found,
      concat(
        lit("shortest coauthor path of "),
        counted(col("length"), "hop", "hops"),
        lit(": "),
        hopText
      )
    ).when(
      col("sourceComponentId") =!= col("targetComponentId"),
      concat(
        lit("no path, because the two researchers are in different connected components ("),
        col("sourceComponentId"),
        lit(" vs "),
        col("targetComponentId"),
        lit(") of this mode and window; no path search was run for this pair")
      )
    ).otherwise(concat(lit("no path found ("), col("status"), lit(")")))
    val template = Seq(
      Words("Benchmark pair "),
      Value("pairId"),
      Words(" ("),
      Value("kind"),
      Words("), window "),
      Value("window"),
      Words(", "),
      Value("mode"),
      Words(": "),
      Value("sourceName"),
      Words(" ("),
      Value("source"),
      Words(") to "),
      Value("targetName"),
      Words(" ("),
      Value("target"),
      Words("): "),
      Computed(outcome),
      Words(".")
    )
    j.select(
      (Seq(
        col("pairId"),
        col("kind"),
        col("source"),
        col("target"),
        col("status"),
        col("length")
      ) ++ build(facts, template, Some(hopFacts)) ++ parts)*
    )
