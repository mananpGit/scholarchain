package scholarchain.core.ids

import scholarchain.core.CoreError
import scholarchain.core.model.{
  DocumentType,
  EdgeType,
  EvidenceType,
  MatchEntityKind,
  RecordRef,
  TimeWindow,
  VectorDocumentType
}

/** Stable, deterministic identifier formulas.
  *
  * Every ID is `<prefix>:<32 lowercase hex>` where the hex is the first 128 bits of SHA-256
  * over the length-prefixed encoding of `[domain tag] ++ parts` (see [[StableHash]]). Inputs
  * are normalised first (see [[Normalization]]), so equivalent spellings of the same external
  * identifier give the same ID. Lists are encoded as their element count followed by the
  * elements, sorted and de-duplicated where the formula says so, which makes the ID independent
  * of input order.
  */
object StableIds:

  /** `res:` = H("scholarchain/researcher/v1", source.wire, normalisedKey).
    *
    * The anchor is an ORCID iD (`source = orcid`) when one is known, otherwise the source's own
    * author key (for example a DBLP person key). Use [[researcherIdForCluster]] to pick the
    * anchor of a resolved cluster deterministically.
    */
  def researcherId(anchor: SourceKey): ResearcherId =
    ResearcherId.fromParts(Seq(anchor.source.wire, anchor.key))

  /** Anchor selection for a resolved researcher cluster, independent of input order:
    *   1. if any anchor is an ORCID iD, the smallest ORCID iD;
    *   2. otherwise the smallest anchor by `(source.wire, key)`.
    * Rejects an empty cluster.
    */
  def selectResearcherAnchor(anchors: Seq[SourceKey]): Either[CoreError, SourceKey] =
    if anchors.isEmpty then Left(CoreError.InvalidField("anchors", "cluster has no anchors"))
    else
      val orcids = anchors.filter(_.source == scholarchain.core.model.SourceType.Orcid)
      Right(if orcids.nonEmpty then orcids.min else anchors.min)

  def researcherIdForCluster(anchors: Seq[SourceKey]): Either[CoreError, ResearcherId] =
    selectResearcherAnchor(anchors).map(researcherId)

  /** `work:` = H("scholarchain/work/v1", "doi", normalisedDoi) when the work has a DOI, else
    * H("scholarchain/work/v1", source.wire, normalisedKey). `doi` is reserved and is never a
    * [[scholarchain.core.model.SourceType]] wire name.
    */
  def workId(anchor: WorkAnchor): WorkId = anchor match
    case WorkAnchor.Doi(d) => WorkId.fromParts(Seq("doi", d))
    case WorkAnchor.Source(k) => WorkId.fromParts(Seq(k.source.wire, k.key))

  /** `work:` for a source record: the DOI anchor if `doi` is defined, else the source key. */
  def workIdFor(source: SourceKey, doi: Option[String]): Either[CoreError, WorkId] =
    doi match
      case Some(raw) => WorkAnchor.doi(raw).map(workId)
      case None => Right(workId(WorkAnchor.Source(source)))

  /** `mnt:` = H("scholarchain/mention/v1", source.wire, normalisedWorkKey, decimal(position)).
    * `position` is the 0-based author slot on the source work. Rejects negative positions.
    */
  def mentionId(work: SourceKey, position: Int): Either[CoreError, MentionId] =
    if position < 0 then Left(CoreError.InvalidField("position", s"negative: $position"))
    else Right(MentionId.fromParts(Seq(work.source.wire, work.key, position.toString)))

  /** `ven:` = H("scholarchain/venue/v1", source.wire, normalisedKey). */
  def venueId(key: SourceKey): VenueId = VenueId.fromParts(Seq(key.source.wire, key.key))

  /** `inst:` = H("scholarchain/institution/v1", source.wire, normalisedKey). Use source `ror`
    * with the ROR ID when one is known.
    */
  def institutionId(key: SourceKey): InstitutionId =
    InstitutionId.fromParts(Seq(key.source.wire, key.key))

  /** `topic:` = H("scholarchain/topic/v1", source.wire, normalisedKey). */
  def topicId(key: SourceKey): TopicId = TopicId.fromParts(Seq(key.source.wire, key.key))

  /** The single edge-ID formula used by every graph edge, including [[coauthorEdgeId]].
    *
    * {{{
    * unwindowed types: edge: = H("scholarchain/edge/v2", edgeType.wire, A, B)
    * windowed types:   edge: = H("scholarchain/edge/v2", edgeType.wire, A, B,
    *                             decimal(window.startYear), decimal(window.endYear), policyVersion)
    * }}}
    *
    * For directed edge types `(A, B) = (from, to)`. For undirected types `(A, B)` is the
    * canonical order `(min, max)` of the two IDs, so both orientations give the same ID.
    * Windowed types (`COAUTHORED_WITH`) require both `window` and `policyVersion`; unwindowed
    * types must have neither, so an edge ID always covers exactly the identifying fields the
    * edge carries. `policyVersion` must be a [[Normalization.token]].
    *
    * '''Documented deviation from the course specification.''' The specification's general rule
    * is "graph edge ID: hash of edge type, canonical endpoints, policy version, and source
    * evidence". This formula hashes the edge type and canonical endpoints for every edge, and the
    * policy version only for policy-derived (windowed) edges. It never hashes source evidence.
    * The reasons:
    *   1. The specification's own, more specific rule for coauthor edges is "hash of canonical
    *      ordered researcher IDs plus graph-window and policy version", with no source
    *      evidence. `COAUTHORED_WITH` is a graph edge, and its generic `GraphEdge` projection
    *      must have the same ID as the [[scholarchain.core.model.CoauthorEdge]], so the two rules
    *      can only both hold if evidence is left out. The specific rule wins.
    *   2. An edge ID is the key for idempotent upserts (Neptune, DynamoDB) and is cited by
    *      evidence items, bundles, and claims (`graph-path` evidence hashes the edge ID). If
    *      evidence fed the ID, then adding one supporting work, or re-parsing a source under a
    *      new run, would retire the edge. Every citing evidence, bundle, and claim ID would
    *      change with it, and stale duplicate edges would be left in the graph.
    *   3. Source evidence is still recorded and reviewable, just not as part of identity:
    *      `CoauthorEdge.representativeWorkIds`, the `supportingWorksUri` edge property, and every
    *      edge's [[scholarchain.core.model.Provenance]] (run ID, input URIs, record counts).
    *   4. Unwindowed edge types (`AUTHORED`, `CITES`, `PUBLISHED_IN`, `AFFILIATED_WITH`,
    *      `HAS_TOPIC`, `RESOLVES_TO`, `DERIVED_FROM`, `SUPPORTED_BY`) carry no `policyVersion`
    *      field, so there is no policy version to hash. Their ID is the identity of the fact
    *      itself. For `RESOLVES_TO`, the deciding policy and run are recorded in the
    *      [[scholarchain.core.model.MatchDecision]] (its ID hashes both) and in the edge's
    *      provenance.
    * Changing this is a breaking change: a new `edge` tag (`v3`), and a version bump of every
    * record that stores or hashes an edge ID. `StableIdSuite` pins the evidence independence.
    */
  def graphEdgeId(
      edgeType: EdgeType,
      from: StableRef,
      to: StableRef,
      window: Option[TimeWindow],
      policyVersion: Option[String]
  ): Either[CoreError, EdgeId] =
    val (a, b) =
      if edgeType.directed || from.value <= to.value then (from.value, to.value)
      else (to.value, from.value)
    (edgeType.windowed, window, policyVersion) match
      case (false, None, None) => Right(EdgeId.fromParts(Seq(edgeType.wire, a, b)))
      case (false, _, _) =>
        Left(
          CoreError.InvalidField(
            "window",
            s"${edgeType.wire} edges are not windowed; window and policyVersion must be absent"
          )
        )
      case (true, Some(w), Some(pv)) =>
        if w.startYear > w.endYear then Left(CoreError.InvalidTimeWindow(w.startYear, w.endYear))
        else
          Normalization.token("policyVersion", pv).map { p =>
            EdgeId.fromParts(
              Seq(edgeType.wire, a, b, w.startYear.toString, w.endYear.toString, p)
            )
          }
      case (true, _, _) =>
        Left(
          CoreError.InvalidField(
            "window",
            s"${edgeType.wire} edges require both a window and a policyVersion"
          )
        )

  /** Edge ID of an unwindowed edge type. Rejects windowed types (use [[coauthorEdgeId]]). */
  def edgeId(edgeType: EdgeType, from: StableRef, to: StableRef): Either[CoreError, EdgeId] =
    graphEdgeId(edgeType, from, to, None, None)

  /** The `COAUTHORED_WITH` edge ID of a canonical pair in a graph window under a policy version:
    * [[graphEdgeId]] with `(A, B) = (pair.low, pair.high)`. A `CoauthorEdge` and the generic
    * `GraphEdge` projection of it therefore always have the same ID.
    */
  def coauthorEdgeId(
      pair: ResearcherPair,
      window: TimeWindow,
      policyVersion: String
  ): Either[CoreError, EdgeId] =
    graphEdgeId(
      EdgeType.CoauthoredWith,
      pair.low.asRef,
      pair.high.asRef,
      Some(window),
      Some(policyVersion)
    )

  /** `chk:` = H("scholarchain/chunk/v1", entityId, sourceVersion, documentType.wire,
    * ordinal, textHash) where `ordinal` is the decimal ordinal or "" when the document is not
    * split, and `textHash` = [[StableHash.textSha256]] of the exact chunk text.
    *
    * Used for text chunks of works and for single-document entity profiles (for example a
    * researcher profile with `ordinal = None`). `sourceVersion` is a [[Normalization.token]]
    * (for example the dataset snapshot key the text came from).
    */
  def chunkId(
      entityId: StableRef,
      sourceVersion: String,
      documentType: DocumentType,
      ordinal: Option[Int],
      text: String
  ): Either[CoreError, ChunkId] =
    if text == null || text.isEmpty then Left(CoreError.InvalidField("text", "must not be empty"))
    else chunkIdForHash(entityId, sourceVersion, documentType, ordinal, StableHash.textSha256(text))

  /** [[chunkId]] when only the text hash (`sha256:<64 hex>`) is at hand. */
  def chunkIdForHash(
      entityId: StableRef,
      sourceVersion: String,
      documentType: DocumentType,
      ordinal: Option[Int],
      textHash: String
  ): Either[CoreError, ChunkId] =
    for
      sv <- Normalization.token("sourceVersion", sourceVersion)
      _ <- ordinal
        .filter(_ < 0)
        .map(o => CoreError.InvalidField("ordinal", s"negative: $o"))
        .toLeft(())
      _ <- Either.cond(
        StableHash.isSha256Ref(textHash),
        (),
        CoreError.InvalidField("textHash", "expected sha256:<64 lowercase hex>")
      )
    yield ChunkId.fromParts(
      Seq(entityId.value, sv, documentType.wire, ordinal.fold("")(_.toString), textHash)
    )

  /** `vec:` = H("scholarchain/vector-key/v1", indexName, documentType.wire, entityId,
    * decimal(window.startYear), decimal(window.endYear), decimal(chunkOrdinal)).
    *
    * The key of one embedded chunk in one S3 Vectors index. The same document chunk of the same
    * entity in the same window always gets the same key, so a re-embedding overwrites the vector
    * in place (idempotent `PutVectors`). The text, its hash, the embedding model, and the run are
    * deliberately not hashed: they are recorded in [[scholarchain.core.model.VectorMetadata]], and
    * a changed text or model replaces the vector instead of leaving a stale duplicate. Use a new
    * index name (for example `-v2`) to keep two embeddings side by side.
    *
    * [[chunkId]] is not reused because it hashes the text (so the key would change with every
    * text edit) and requires a referable stable ID, while community and path entities are
    * identified by graph-stage tokens.
    *
    *   - `indexName` must satisfy the S3 Vectors index naming rule
    *     ([[scholarchain.core.validation.AwsNames.isVectorIndex]]).
    *   - `entityId` is a [[Normalization.token]]: a stable ID (`res:`, `work:`, ...) or a
    *     graph-stage token such as a community or path-pair ID.
    *   - `window` is the analysis window; unwindowed documents use the baseline filing window
    *     (`1000-2027` in the Phase 6 export). Rejects `startYear > endYear`.
    *   - `chunkOrdinal` is the 0-based chunk number, 0 for a document that is not split. Rejects
    *     negative ordinals.
    */
  def vectorKey(
      indexName: String,
      documentType: VectorDocumentType,
      entityId: String,
      window: TimeWindow,
      chunkOrdinal: Int
  ): Either[CoreError, VectorKey] =
    for
      index <- Either.cond(
        scholarchain.core.validation.AwsNames.isVectorIndex(indexName),
        indexName,
        CoreError.InvalidField(
          "indexName",
          s"not an S3 Vectors index name (${scholarchain.core.validation.AwsNames.VectorIndexRule})"
        )
      )
      entity <- Normalization.token("entityId", entityId)
      _ <- TimeWindow.check(window).headOption.toLeft(())
      _ <- Either.cond(
        chunkOrdinal >= 0,
        (),
        CoreError.InvalidField("chunkOrdinal", s"negative: $chunkOrdinal")
      )
    yield VectorKey.fromParts(
      Seq(
        index,
        documentType.wire,
        entity,
        window.startYear.toString,
        window.endYear.toString,
        chunkOrdinal.toString
      )
    )

  /** `snap:` = H("scholarchain/dataset-snapshot/v1", datasetId, snapshotKey), both normalised
    * with [[Normalization.sourceKey]]. `datasetId` and `snapshotKey` are the dataset manifest's
    * `datasets[].id` and `datasets[].snapshot.id` (for example `dblp`, `dblp-2026-10-03`): the
    * upstream snapshot.
    *
    * That is not the manifest's per-input `snapshot_label` (for example
    * `dblp-2026-10-03-prefix-33554431` or `dblp-2026-10-03-sample-63`), which names a bounded prefix
    * or sample of a snapshot and is what Hadoop uses in output paths and sidecars. Hadoop does not
    * call this function, so a label appears in no `snap:` ID today.
    */
  def snapshotId(datasetId: String, snapshotKey: String): Either[CoreError, SnapshotId] =
    for
      d <- Normalization.sourceKey(datasetId)
      s <- Normalization.sourceKey(snapshotKey)
    yield SnapshotId.fromParts(Seq(d, s))

  /** `clm:` = H("scholarchain/claim/v1", text, n, e1..en) where `text` is the exact claim text
    * and `e1..en` are the cited evidence IDs sorted and de-duplicated. Verification status,
    * confidence, and uncertainty are results about the claim and are not hashed.
    */
  def claimId(text: String, evidenceIds: Seq[EvidenceId]): ClaimId =
    val ids = evidenceIds.map(_.value).distinct.sorted
    ClaimId.fromParts(text +: ids.size.toString +: ids)

  /** `mdec:` = H("scholarchain/match-decision/v1", sourceId, targetId, policyVersion, runId).
    *
    * Identifies one decision about one ordered `(source, target)` pair made by one run under one
    * policy version. The decision timestamp, features, outcome, confidence, and model version
    * are deliberately not hashed: a rerun of the same run ID overwrites the same decision.
    */
  def decisionId(
      sourceId: StableRef,
      targetId: StableRef,
      policyVersion: String,
      runId: RunId
  ): Either[CoreError, DecisionId] =
    Normalization
      .token("policyVersion", policyVersion)
      .map(pv => DecisionId.fromParts(Seq(sourceId.value, targetId.value, pv, runId.value)))

  /** `mcand:` = H("scholarchain/match-candidate/v1", entityKind.wire, L.recordId, L.source.wire,
    * L.sourceKey, R.recordId, R.source.wire, R.sourceKey, featureSetVersion) where `(L, R)` are the
    * two references in canonical order (ascending `recordId`).
    *
    * Identifies one pair of source records under one feature-set version, so either argument order
    * gives the same ID. The source and source key are hashed because one DOI-anchored work ID can
    * cover several source records, whose features can differ; two such records paired with the
    * same other work are two candidates. The run, blocking keys, and feature values are
    * deliberately not hashed: a candidate keeps its ID across reruns and code changes, so labels
    * and adjudication caches keyed on it survive them, and the pair is the same however many keys
    * found it. Rejects two references with the same `recordId` (records that already share a stable
    * ID are not a matching problem; see [[scholarchain.core.model.ExactIdentifierMatch]]).
    */
  def candidateId(
      entityKind: MatchEntityKind,
      a: RecordRef,
      b: RecordRef,
      featureSetVersion: String
  ): Either[CoreError, CandidateId] =
    val c = a.recordId.value.compareTo(b.recordId.value)
    if c == 0 then Left(CoreError.SelfPair(a.recordId.value))
    else
      val (l, r) = if c < 0 then (a, b) else (b, a)
      for
        fsv <- Normalization.token("featureSetVersion", featureSetVersion)
        leftKey <- Normalization.keyFor(l.source, l.sourceKey)
        rightKey <- Normalization.keyFor(r.source, r.sourceKey)
      yield CandidateId.fromParts(
        Seq(
          entityKind.wire,
          l.recordId.value,
          l.source.wire,
          leftKey,
          r.recordId.value,
          r.source.wire,
          rightKey,
          fsv
        )
      )

  /** `evd:` = H("scholarchain/evidence/v1", evidenceType.wire, n, s1..sn, statement) where
    * `s1..sn` are the source record IDs sorted and de-duplicated and `statement` is the exact
    * statement text.
    */
  def evidenceId(
      evidenceType: EvidenceType,
      sourceRecordIds: Seq[StableRef],
      statement: String
  ): EvidenceId =
    val ids = sourceRecordIds.map(_.value).distinct.sorted
    EvidenceId.fromParts((evidenceType.wire +: ids.size.toString +: ids) :+ statement)

  /** `bnd:` = H("scholarchain/bundle/v1", question, n, e1..en) where `e1..en` are the evidence
    * IDs sorted and de-duplicated and `question` is the exact question text.
    */
  def bundleId(question: String, evidenceIds: Seq[EvidenceId]): BundleId =
    val ids = evidenceIds.map(_.value).distinct.sorted
    BundleId.fromParts((question +: ids.size.toString +: ids))

  /** `run:` = H("scholarchain/run/v2", stage, gitCommit, datasetId, manifestVersion or "",
    * manifestChecksum or "", configHash, n, u1..un) where `u1..un` are the input URIs sorted and
    * de-duplicated and `configHash` is the [[runConfigHash]] of the run's thresholds and
    * parameters (`sha256:<64 hex>`).
    *
    * The same stage on the same commit over the same manifest, inputs, and configuration always
    * has the same run ID, which makes reruns idempotent (they overwrite the same output prefix).
    * Changing any threshold or parameter changes the run ID, so two runs that differ only in
    * configuration never share an output prefix. No timestamp is an input.
    *
    * Rejects (first failure wins, commit before config hash) a `gitCommit` that is not exactly
    * 40 lowercase hex characters (a full SHA-1 commit, never an abbreviation or a branch name)
    * and a `configHash` that is not `sha256:<64 lowercase hex>`, so a run ID can never be minted
    * from inputs that [[scholarchain.core.model.Provenance]] would reject.
    */
  def runId(
      stage: String,
      gitCommit: String,
      datasetId: String,
      manifestVersion: Option[String],
      manifestChecksum: Option[String],
      configHash: String,
      inputUris: Seq[String]
  ): Either[CoreError, RunId] =
    if !isGitCommit(gitCommit) then
      Left(CoreError.InvalidField("gitCommit", "expected 40 lowercase hex characters"))
    else if !StableHash.isSha256Ref(configHash) then
      Left(CoreError.InvalidField("configHash", "expected sha256:<64 lowercase hex>"))
    else
      val uris = inputUris.distinct.sorted
      Right(
        RunId.fromParts(
          Seq(
            stage,
            gitCommit,
            datasetId,
            manifestVersion.getOrElse(""),
            manifestChecksum.getOrElse(""),
            configHash,
            uris.size.toString
          ) ++ uris
        )
      )

  private val GitCommit = "^[0-9a-f]{40}$".r

  /** A full git commit: exactly 40 lowercase hex characters. */
  def isGitCommit(s: String): Boolean = s != null && GitCommit.matches(s)

  private val RunConfigTag = "scholarchain/run-config/v1"

  /** Hash of a run's configuration (thresholds and parameters):
    *
    * {{{
    * sha256:hex( SHA-256( encode("scholarchain/run-config/v1", n, k1, v1, ..., kn, vn) ) )
    * }}}
    *
    * with `encode` as in [[StableHash.encode]] and the entries sorted by key. Keys are the
    * configuration key names (for example `scholarchain.entity-resolution.thresholds.match`)
    * and values are their canonical text (callers must render numbers one way, for example
    * `0.85`, never `0.850`). The order of the map is irrelevant and the empty configuration is
    * valid. Secrets must never be passed in.
    */
  def runConfigHash(params: Map[String, String]): String =
    val sorted = params.toSeq.sortBy(_._1)
    val parts = RunConfigTag +: sorted.size.toString +: sorted.flatMap((k, v) => Seq(k, v))
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(StableHash.encode(parts))
    "sha256:" + hash.map(b => f"${b & 0xff}%02x").mkString
