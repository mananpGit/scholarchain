package scholarchain.storage.testkit

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions
import scholarchain.storage.dynamodb.{EntityLink, QuerySessionTurn, ResearcherMetricItem}

/** Valid core and storage records for tests, built through the core formulas. */
object Records:
  extension [E, A](e: Either[E, A])
    def ok: A = e.fold(err => throw AssertionError(s"invalid fixture: $err"), identity)

  val Commit = "0123456789abcdef0123456789abcdef01234567"
  val ManifestSha = "sha256:" + "ab" * 32
  val ConfigHash: String = StableIds.runConfigHash(Map("k" -> "v"))

  val provenance: Provenance = Provenance
    .create(
      "dblp",
      None,
      Some(ManifestSha),
      ConfigHash,
      "spark-build-graph",
      Commit,
      Seq("s3://in/x"),
      Seq("s3://out/y"),
      1,
      1,
      0,
      Nil,
      Nil
    )
    .ok

  val runId: RunId = provenance.runId
  def run(n: Int): RunId = StableIds
    .runId(s"stage-$n", Commit, "dblp", None, Some(ManifestSha), ConfigHash, Seq("s3://in"))
    .ok

  def evidence(statement: String, ids: Seq[StableRef]): EvidenceItem =
    EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      StableIds.evidenceId(EvidenceType.Coauthorship, ids, statement),
      EvidenceType.Coauthorship,
      None,
      None,
      None,
      ids,
      statement,
      Nil,
      0.9,
      provenance
    )

  val e1: EvidenceItem = evidence(
    "Alice and Bob coauthored three works.",
    Seq(FixtureIds.res("alice").asRef, FixtureIds.res("bob").asRef)
  )
  val e2: EvidenceItem = evidence(
    "Bob and Carol coauthored one work.",
    Seq(FixtureIds.res("bob").asRef, FixtureIds.res("carol").asRef)
  )

  def bundle(
      question: String = "Who did Alice work with?",
      items: Seq[EvidenceItem] = Seq(e1, e2)
  ): EvidenceBundle =
    EvidenceBundle(
      SchemaVersions.EvidenceBundle.current,
      StableIds.bundleId(question, items.map(_.evidenceId)),
      question,
      items
    )

  def claim(text: String, ev: Seq[EvidenceItem]): AnswerClaim =
    AnswerClaim
      .create(text, ev.map(_.evidenceId), VerificationStatus.Verified, 0.8, None)
      .left
      .map(_.toString)
      .ok

  def ledgerStarted(id: RunId = runId, at: String = "2026-11-17T10:00:00Z"): RunLedgerEntry =
    RunLedgerEntry(
      SchemaVersions.RunLedgerEntry.current,
      id,
      "storage-test",
      RunStatus.Started,
      at,
      None,
      None,
      None
    )

  def artifact(
      name: String = "neptune/researcher-nodes",
      id: RunId = runId,
      count: Long = 6
  ): ArtifactRecord =
    ArtifactRecord(
      SchemaVersions.ArtifactRecord.current,
      name,
      id,
      "storage-test",
      "s3://bucket/graph/x.csv",
      "csv",
      None,
      count,
      Some("sha256:" + "cd" * 32),
      "s3://bucket/reports/_provenance.json"
    )

  def turn(n: Int, q: String = "Who did Alice work with?"): QuerySessionTurn =
    QuerySessionTurn(
      "session-0001",
      n,
      "2026-11-17T10:00:00Z",
      q,
      Some(bundle().bundleId),
      Some("Alice worked with Bob.")
    )

  def link(version: Long = 1, resolution: String = "exact-anchor"): EntityLink =
    EntityLink(
      FixtureIds.mnt("m1"),
      FixtureIds.res("alice"),
      FixtureIds.work("w1"),
      FixtureIds.edge("RESOLVES_TO", "mnt", "m1", "res", "alice"),
      resolution,
      runId,
      version
    )

  def metric(version: Long = 1, publications: Long = 3): ResearcherMetricItem =
    ResearcherMetricItem(
      FixtureIds.res("alice"),
      TimeWindow(2016, 2020),
      publications,
      1,
      3,
      1.0,
      1,
      1,
      Seq(FixtureIds.work("w1")),
      Some(FixtureIds.mturi("alice", 2016, 2020)),
      3.0,
      "comp-7",
      2,
      Some(1),
      Some("com-7"),
      false,
      0,
      runId,
      version
    )

  val TextBucket = "example-runtime-bucket"

  def vectorMetadata(
      entity: ResearcherId = FixtureIds.res("alice"),
      textSha: String,
      textUri: String,
      topics: Seq[TopicId] = Seq(FixtureIds.topic("t1")),
      institutions: Seq[InstitutionId] = Seq(FixtureIds.inst("i1")),
      model: String = "voyage-4-lite"
  ): VectorMetadata =
    VectorMetadata(
      SchemaVersions.VectorMetadata.current,
      VectorDocumentType.ResearcherProfile,
      entity.value,
      0,
      Some(entity),
      2016,
      2020,
      "dblp",
      topics,
      institutions,
      Some("com-7"),
      model,
      textSha,
      runId,
      textUri
    )

  /** The index spec a test writer targets: the same shape `VectorIndexCatalog.specs` builds,
    * with the metric always explicit (the writer has no default metric).
    */
  def indexSpec(
      name: String,
      dimension: Int,
      metric: scholarchain.core.config.DistanceMetric
  ): scholarchain.storage.vectors.VectorIndexSpec =
    scholarchain.storage.vectors.VectorIndexSpec(
      VectorDocumentType.ResearcherProfile,
      name,
      dimension,
      metric,
      "float32",
      "ENHANCED",
      scholarchain.storage.vectors.VectorMetadataCodec.NonFilterableKeys
    )

  /** A deterministic fake embedding (Phase 7 calls no embedding API). */
  def fakeVector(seed: Int, dim: Int = 1024): Array[Float] =
    val r = new java.util.Random(seed.toLong)
    Array.fill(dim)(r.nextFloat() - 0.5f)
