package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions

/** Valid, fully deterministic example records. Every value is built through the public smart
  * constructors and ID formulas, so a fixture is valid by construction or the suite fails to
  * initialise.
  */
object Fixtures:
  extension [E, A](e: Either[E, A])
    def orFail: A = e.fold(err => throw AssertionError(s"invalid fixture: $err"), identity)

  val DecidedAt: String = "2026-10-28T14:03:07Z"

  val Orcid = "0000-0002-1825-0097"
  val DblpWorkKey = "conf/kdd/CarberryL20"
  val Doi = "10.5555/scholarchain.0001"
  val GitCommit = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c"
  val ManifestChecksum = "sha256:" + "0123456789abcdef" * 4
  val CoauthorPolicy = "coauthor-policy-2026.1"
  val ErPolicy = "er-policy-2026.1"
  val DblpSnapshot = "dblp-2026-10-03"

  /** Per-edge, per-window pointer (see `GraphEdge.CoauthorKeys.SupportingWorksUri`): the full
    * supporting-work list of the fixture coauthor edge (`edge:a34df296...`, r1-r2) in the
    * 2018-2020 window only, never a window-wide prefix shared by several edges.
    */
  val SupportingWorksUri =
    "s3://scholarchain-curated-example/graph/coauthor-edge-support/policy=coauthor-policy-2026.1/window=2018-2020/edge-a34df29613d270b15d5d96c57269c387.jsonl"

  /** The example layout of a per-edge supporting-work list: one file per edge ID under its
    * policy and window. Test-only; the layout itself is owned by the graph stage.
    */
  def supportingWorksUriFor(edge: CoauthorEdge): String =
    val hex = edge.edgeId.value.stripPrefix("edge:")
    "s3://scholarchain-curated-example/graph/coauthor-edge-support/" +
      s"policy=${edge.policyVersion}/" +
      s"window=${edge.window.startYear}-${edge.window.endYear}/edge-$hex.jsonl"

  /** Per-researcher, per-window pointer (see `ResearcherMetrics.maximumTeamWorksUri`): the list
    * of r1 (`res:9d92d17d...`) in the 2018-2020 window only, never a window-wide prefix.
    */
  val MaximumTeamWorksUri =
    "s3://scholarchain-curated-example/graph/researcher-metrics/maximum-team-works/window=2018-2020/res-9d92d17d3c8081576f9c015f20973c6c.jsonl"

  /** The example layout of a per-researcher maximum-team list: one file per researcher ID under
    * its window. Test-only; core has no production helper because the layout itself is owned by
    * the graph stage (core only checks that the pointer is an absolute URI).
    */
  def maximumTeamWorksUriFor(researcherId: ResearcherId, startYear: Int, endYear: Int): String =
    val hex = researcherId.value.stripPrefix("res:")
    "s3://scholarchain-curated-example/graph/researcher-metrics/maximum-team-works/" +
      s"window=$startYear-$endYear/res-$hex.jsonl"

  def maximumTeamWorksUriFor(m: ResearcherMetrics): String =
    maximumTeamWorksUriFor(m.researcherId, m.windowStartYear, m.windowEndYear)

  /** The thresholds and parameters of the fixture runs, in canonical text. */
  val RunConfig: Map[String, String] = Map(
    "scholarchain.entity-resolution.thresholds.match" -> "0.85",
    "scholarchain.entity-resolution.thresholds.possible-match" -> "0.6",
    "scholarchain.graph.time-window.start-year" -> "2018",
    "scholarchain.graph.time-window.end-year" -> "2020",
    "scholarchain.graph.coauthor-edge.representative-work-cap" -> "5"
  )
  val RunConfigHash: String = StableIds.runConfigHash(RunConfig)

  val provenance: Provenance = Provenance
    .create(
      datasetId = "dblp-sample",
      manifestVersion = Some("2026-10-01"),
      manifestChecksum = Some(ManifestChecksum),
      configHash = RunConfigHash,
      stage = "hadoop-parse-dblp",
      gitCommit = GitCommit,
      inputUris = Seq("s3://scholarchain-raw-example/dblp/dblp-sample.xml.gz"),
      outputUris = Seq("s3://scholarchain-curated-example/works/"),
      inputRecordCount = 1000L,
      outputRecordCount = 990L,
      rejectedRecordCount = 10L,
      rejectedRecordUris = Seq("s3://scholarchain-curated-example/rejected/works/part-00000"),
      counters = Seq(ProvenanceCounter("scholarchain.parse", "MALFORMED_RECORD", 10L))
    )
    .orFail

  val erProvenance: Provenance = Provenance
    .create(
      datasetId = "dblp-sample",
      manifestVersion = Some("2026-10-01"),
      manifestChecksum = Some(ManifestChecksum),
      configHash = RunConfigHash,
      stage = "entity-resolution-authors",
      gitCommit = GitCommit,
      inputUris = Seq("s3://scholarchain-curated-example/mentions/"),
      outputUris = Seq("s3://scholarchain-curated-example/match-decisions/"),
      inputRecordCount = 990L,
      outputRecordCount = 990L,
      rejectedRecordCount = 0L,
      rejectedRecordUris = Nil,
      counters = Nil
    )
    .orFail

  /** Provenance of the graph-build stage, for static graph edges that the parse stage does not
    * produce (for example `SUPPORTED_BY`). Not used by any golden file.
    */
  val graphProvenance: Provenance = Provenance
    .create(
      datasetId = "dblp-sample",
      manifestVersion = Some("2026-10-01"),
      manifestChecksum = Some(ManifestChecksum),
      configHash = RunConfigHash,
      stage = "spark-build-graph",
      gitCommit = GitCommit,
      inputUris = Seq("s3://scholarchain-curated-example/works/"),
      outputUris = Seq("s3://scholarchain-curated-example/graph/edges/"),
      inputRecordCount = 990L,
      outputRecordCount = 990L,
      rejectedRecordCount = 0L,
      rejectedRecordUris = Nil,
      counters = Nil
    )
    .orFail

  val orcidAnchor: SourceKey = SourceKey.of(SourceType.Orcid, Orcid).orFail
  val dblpAuthorKey: SourceKey = SourceKey.of(SourceType.Dblp, "homepages/l/AdaLovelace").orFail
  val r1: ResearcherId = StableIds.researcherId(orcidAnchor)
  val r2: ResearcherId = StableIds.researcherId(dblpAuthorKey)

  val workKey: SourceKey = SourceKey.of(SourceType.Dblp, DblpWorkKey).orFail
  val w1: WorkId = StableIds.workIdFor(workKey, Some(Doi)).orFail
  val citedWork: WorkId =
    StableIds.workId(
      WorkAnchor.Source(SourceKey.of(SourceType.Dblp, "journals/cacm/Turing50").orFail)
    )
  val w2019: WorkId =
    StableIds.workId(
      WorkAnchor.Source(SourceKey.of(SourceType.Dblp, "conf/kdd/CarberryL19").orFail)
    )
  val venueKey: SourceKey = SourceKey.of(SourceType.Dblp, "conf/kdd").orFail
  val topicKey: SourceKey = SourceKey.of(SourceType.OpenAlex, "T10001").orFail
  val instKey: SourceKey = SourceKey.of(SourceType.Ror, "03yrm5c26").orFail
  val m0: MentionId = StableIds.mentionId(workKey, 0).orFail

  val venue: Venue = Venue(
    SchemaVersions.Venue.current,
    StableIds.venueId(venueKey),
    SourceType.Dblp,
    "conf/kdd",
    "Knowledge Discovery and Data Mining",
    Some("KDD"),
    provenance
  )

  val topic: Topic = Topic(
    SchemaVersions.Topic.current,
    StableIds.topicId(topicKey),
    SourceType.OpenAlex,
    "T10001",
    "Graph Mining",
    None,
    provenance
  )

  val institution: Institution = Institution(
    SchemaVersions.Institution.current,
    StableIds.institutionId(instKey),
    SourceType.Ror,
    "03yrm5c26",
    "California Digital Library",
    Some("03yrm5c26"),
    Some("US"),
    provenance
  )

  val Title = "Stable Identifiers for Scholarly Graphs"

  val work: WorkRecord = WorkRecord(
    SchemaVersions.WorkRecord.current,
    w1,
    SourceType.Dblp,
    DblpWorkKey,
    Some(Doi),
    Some("2101.00001"),
    Title,
    "stable identifiers for scholarly graphs",
    Some(2020),
    Some(venue.venueId),
    Some("s3://scholarchain-curated-example/abstracts/conf-kdd-CarberryL20.txt"),
    Seq(topic.topicId),
    Seq(citedWork),
    provenance
  )

  val mention: AuthorMention = AuthorMention(
    SchemaVersions.AuthorMention.current,
    m0,
    w1,
    SourceType.Dblp,
    DblpWorkKey,
    0,
    "Josiah Carberry",
    Some(Orcid),
    Some("homepages/c/JosiahCarberry"),
    Seq("Brown University"),
    provenance
  )

  val researcher: CanonicalResearcher = CanonicalResearcher(
    SchemaVersions.CanonicalResearcher.current,
    r1,
    "Josiah Carberry",
    SourceType.Orcid,
    Orcid,
    Some(Orcid),
    Seq(m0),
    Seq(institution.institutionId),
    provenance
  )

  val authorship: AuthorshipRecord = AuthorshipRecord(
    SchemaVersions.AuthorshipRecord.current,
    r1,
    w1,
    m0,
    0,
    MatchOutcome.Accepted,
    0.97,
    provenance
  )

  val matchDecision: MatchDecision = MatchDecision
    .create(
      sourceId = m0.asRef,
      targetId = r1.asRef,
      // Inserted out of key order on purpose: the codec must write keys sorted.
      features = Map("orcid.equal" -> 1.0, "name.jaro-winkler" -> 0.96, "coauthor.overlap" -> 0.5),
      decision = MatchOutcome.Accepted,
      confidence = 0.97,
      reasonCodes = Seq("ORCID_EXACT"),
      rulesFired = Seq("orcid-exact-match"),
      policyVersion = ErPolicy,
      modelVersion = Some("fs-model-3"),
      decidedAt = DecidedAt,
      provenance = erProvenance
    )
    .orFail

  val team: PublicationTeam =
    PublicationTeam(SchemaVersions.PublicationTeam.current, w1, Some(2020), Seq(r1, r2), provenance)

  val pair: ResearcherPair = ResearcherPair.of(r1, r2).orFail

  val pairCandidate: CoauthorPairCandidate = CoauthorPairCandidate(
    SchemaVersions.CoauthorPairCandidate.current,
    pair,
    w1,
    Some(2020),
    2,
    provenance
  )

  val window: TimeWindow = TimeWindow.of(2018, 2020).orFail

  val supportingWorks: Seq[SupportingWork] =
    Seq(SupportingWork(w1, 2020), SupportingWork(w2019, 2019))

  val coauthorEdge: CoauthorEdge =
    CoauthorEdge
      .create(
        r2,
        r1,
        window,
        CoauthorPolicy,
        1.0,
        supportingWorks,
        CoauthorEdge.DefaultRepresentativeWorkCap,
        provenance
      )
      .orFail

  val metrics: ResearcherMetrics = ResearcherMetrics(
    SchemaVersions.ResearcherMetrics.current,
    researcherId = r1,
    publicationCount = 2L,
    distinctCoauthorCount = 1L,
    totalCoauthorOccurrences = 2L,
    averageCoauthorsPerPaper = 1.0,
    maximumCoauthorsOnOnePaper = 1,
    maximumTeamWorkCount = 2L,
    maximumTeamWorkIds = ResearcherMetrics
      .selectMaximumTeamWorks(supportingWorks, ResearcherMetrics.DefaultMaximumTeamWorkCap)
      .orFail,
    maximumTeamWorksUri = Some(MaximumTeamWorksUri),
    weightedDegree = 1.0,
    componentId = "component-0001",
    communityId = Some("community-17"),
    bridgeScore = Some(0.25),
    coreness = Some(1),
    windowStartYear = 2018,
    windowEndYear = 2020,
    provenance = provenance
  )

  val graphNode: GraphNode = GraphNode(
    SchemaVersions.GraphNode.current,
    r1.asRef,
    NodeType.Researcher,
    "Josiah Carberry",
    Seq(GraphProperty("orcid", Orcid)),
    provenance
  )

  val graphEdge: GraphEdge = GraphEdge(
    SchemaVersions.GraphEdge.current,
    StableIds.edgeId(EdgeType.Authored, r1.asRef, w1.asRef).orFail,
    r1.asRef,
    EdgeType.Authored,
    w1.asRef,
    None,
    None,
    None,
    Map.empty,
    provenance
  )

  val coauthorGraphEdge: GraphEdge =
    CoauthorEdge.toGraphEdge(coauthorEdge, SupportingWorksUri).orFail

  val AbstractText = "We define deterministic identifiers for scholarly graph records."
  val ProfileText = "Josiah Carberry is a researcher in graph mining (ORCID 0000-0002-1825-0097)."

  val abstractChunk: ChunkId =
    StableIds
      .chunkId(w1.asRef, DblpSnapshot, DocumentType.WorkAbstract, Some(0), AbstractText)
      .orFail
  val profileChunk: ChunkId =
    StableIds
      .chunkId(r1.asRef, DblpSnapshot, DocumentType.ResearcherProfile, None, ProfileText)
      .orFail
  val dblpSnapshot: SnapshotId = StableIds.snapshotId("dblp", DblpSnapshot).orFail

  private def evidence(
      t: EvidenceType,
      sources: Seq[StableRef],
      statement: String,
      path: Seq[StableRef],
      score: Double,
      workId: Option[WorkId] = None,
      sourceUri: Option[String] = None,
      chunkId: Option[ChunkId] = None
  ): EvidenceItem =
    EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      StableIds.evidenceId(t, sources, statement),
      t,
      workId,
      sourceUri,
      chunkId,
      sources,
      statement,
      path,
      score,
      provenance
    )

  val authorshipEvidence: EvidenceItem = evidence(
    EvidenceType.Authorship,
    Seq(r1.asRef, w1.asRef),
    "Josiah Carberry is an author of 'Stable Identifiers for Scholarly Graphs' (2020).",
    Nil,
    0.9,
    workId = Some(w1)
  )

  val pathEvidence: EvidenceItem = evidence(
    EvidenceType.GraphPath,
    Seq(coauthorEdge.edgeId.asRef),
    "Josiah Carberry and Ada Lovelace share 2 works between 2018 and 2020.",
    Seq(r1.asRef, w1.asRef, r2.asRef),
    0.8
  )

  val textEvidence: EvidenceItem = evidence(
    EvidenceType.TextPassage,
    Seq(w1.asRef, abstractChunk.asRef),
    AbstractText,
    Nil,
    0.7,
    workId = Some(w1),
    sourceUri = Some("https://doi.org/10.5555/scholarchain.0001"),
    chunkId = Some(abstractChunk)
  )

  val question = "Who has Josiah Carberry coauthored with?"

  val bundle: EvidenceBundle = EvidenceBundle(
    SchemaVersions.EvidenceBundle.current,
    StableIds.bundleId(
      question,
      Seq(authorshipEvidence.evidenceId, pathEvidence.evidenceId, textEvidence.evidenceId)
    ),
    question,
    Seq(authorshipEvidence, pathEvidence, textEvidence)
  )

  val plan: QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan.current,
    question,
    Seq(
      QueryStep(QueryOperation.EntityLookup, Seq(r1.asRef), None, None, Some(1)),
      QueryStep(QueryOperation.CoauthorNeighbors, Seq(r1.asRef), Some(window), None, Some(10))
    )
  )

  val claim: AnswerClaim = AnswerClaim
    .create(
      "Josiah Carberry coauthored with Ada Lovelace.",
      Seq(pathEvidence.evidenceId),
      VerificationStatus.Verified,
      0.9,
      Some("Only works published between 2018 and 2020 were searched.")
    )
    .orFail

  val answer: AnswerResponse = AnswerResponse(
    SchemaVersions.AnswerResponse.current,
    question,
    "Josiah Carberry coauthored with Ada Lovelace [evidence 1].",
    "example-model-id",
    plan,
    bundle,
    Seq(claim)
  )
