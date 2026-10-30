package scholarchain.core.wire

/** Schema-version registry and migration notes for every versioned core record.
  *
  * Policy
  *   - Every persisted or wire record carries an integer `schemaVersion`. Value objects nested
  *     inside a record (`TimeWindow`, `SupportingWork`, `ProvenanceCounter`, `GraphProperty`,
  *     `QueryStep`, `ResearcherPair`) are versioned by their enclosing record.
  *   - Any change to a record's wire form (field added, removed, renamed, retyped, reordered;
  *     enum wire name added or renamed; ID formula changed; a nested record's version bumped)
  *     bumps that record's `current` version, adds a migration note below, and updates the
  *     frozen golden JSON in `modules/core/src/test/resources/golden/`.
  *   - Readers keep accepting older versions listed in `supported` until a note here retires
  *     them. Unsupported versions are rejected with `CoreError.UnsupportedSchemaVersion`.
  *   - Stable-ID formulas are versioned separately by the `/vN` domain tag in
  *     `scholarchain.core.ids.IdKind`.
  *
  * Migration notes
  *   - v1 (initial contract, 2026-10): all records. Never written by any stage. The only v1
  *     artefact in the repository is the frozen test fixture
  *     `src/test/resources/golden/v1/Venue.json`, committed on purpose so that the retirement of
  *     v1 stays tested (see `SchemaVersionSuite`); it is not data.
  *   - v2 (2026-10-28, specification alignment). Decision: bump instead of redefining v1. v1
  *     had no consumers, so either was possible. A bump keeps the rule "every wire change bumps
  *     the version" without exceptions, and any stray v1 file fails loudly with
  *     `UnsupportedSchemaVersion` instead of being misread under new semantics.
  *       - Additive only (v1 stays supported, v1 payloads decode unchanged): `AuthorMention`,
  *         `CanonicalResearcher`, `Venue`, `Institution`, `Topic`. Change: `SourceType` gained
  *         `arxiv`, `opencitations`, `semanticscholar`. v1 readers reject the new names.
  *       - Breaking (v1 retired, no migration, because v1 data does not exist):
  *           - `WorkRecord`: + `arxivId`, `normalizedTitle`, `abstractTextRef`; new `SourceType`
  *             values.
  *           - `AuthorshipRecord`: `MatchOutcome` is now `ACCEPTED | REJECTED | UNRESOLVED |
  *             CONFLICT` (was `match | possible-match | non-match`).
  *           - `CoauthorEdge`: + `policyVersion`, `jointPublicationCount`,
  *             `firstCollaborationYear`, `lastCollaborationYear`, `representativeWorkIds`;
  *             - `sharedWorkCount`, `workIds`; edge ID now hashes window and policy version
  *             (`edge` tag v2).
  *           - `ResearcherMetrics`: the generic `window` + `metrics` list is replaced by named
  *             fields and `windowStartYear` / `windowEndYear`. `MetricValue` is removed.
  *           - `GraphNode`: `NodeType` wire names are UPPER_SNAKE; + `AUTHOR_MENTION`,
  *             `TEXT_CHUNK`, `DATASET_SNAPSHOT`.
  *           - `GraphEdge`: field order `edgeId, fromId, edgeType, toId`; + `policyVersion`,
  *             `properties`; `EdgeType` wire names are UPPER_SNAKE (`coauthored` became
  *             `COAUTHORED_WITH`); + `RESOLVES_TO`, `DERIVED_FROM`, `SUPPORTED_BY`; edge IDs
  *             use tag v2.
  *           - `EvidenceItem`: + `workId`, `sourceUri`, `chunkId`.
  *           - `EvidenceBundle`, `AnswerResponse`: nest v2 records.
  *           - `AnswerClaim`: + `claimId`, `uncertainty`; `status` is renamed to
  *             `verificationStatus` with values `VERIFIED | PARTIALLY_SUPPORTED | UNSUPPORTED |
  *             CONFLICTING`.
  *       - Unchanged (still v1): `Provenance`, `PublicationTeam`, `CoauthorPairCandidate`,
  *         `QueryPlan`.
  *       - New at v1: `MatchDecision` (moved into core by human directive).
  *   - Run configuration hash (2026-10-28). Decision: `Provenance` gains `configHash`
  *     (`sha256:<64 hex>`, required) and the run ID formula moves to tag `run/v2`, which hashes
  *     it (see `StableIds.runId` and `StableIds.runConfigHash`). Neither v1 `Provenance` nor
  *     any v1 run ID was ever written by a stage, so no data migration exists; a v1 payload
  *     fails loudly with `UnsupportedSchemaVersion`. Per the nested-record rule above, every
  *     record that embeds `Provenance` bumps too, and the previous version is retired:
  *       - `Provenance`: 1 -> 2 (breaking, {2}).
  *       - 2 -> 3 (breaking, {3}): `WorkRecord`, `AuthorMention`, `CanonicalResearcher`,
  *         `AuthorshipRecord`, `CoauthorEdge`, `ResearcherMetrics`, `Venue`, `Institution`,
  *         `Topic`, `GraphNode`, `GraphEdge`, `EvidenceItem`, `EvidenceBundle`,
  *         `AnswerResponse`. This retires the additive v1 read path of `AuthorMention`,
  *         `CanonicalResearcher`, `Venue`, `Institution`, and `Topic`, because their v1 and v2
  *         payloads embed a retired `Provenance`.
  *       - 1 -> 2 (breaking, {2}): `MatchDecision`, `PublicationTeam`,
  *         `CoauthorPairCandidate`.
  *       - Unchanged: `QueryPlan` (v1), `AnswerClaim` (v2); they embed no `Provenance`.
  *     `MatchDecision.decisionId` hashes the run ID, so every decision ID changes with it.
  *   - Maximum-team cap (2026-10-29). `ResearcherMetrics` 3 -> 4 (breaking, {4}): +
  *     `maximumTeamWorkCount` (size of the full list) and `maximumTeamWorksUri` (absolute URI of
  *     the full list, present exactly when the count is > 0), after `maximumCoauthorsOnOnePaper`
  *     and around `maximumTeamWorkIds`. `maximumTeamWorkIds` is now a capped sample (configured
  *     cap, default and maximum 100; earliest year, then lowest work ID; stored sorted by work
  *     ID) and is empty when `maximumCoauthorsOnOnePaper` is 0 (v3 required it to be non-empty
  *     whenever there were works, so it listed every solo work). v3 is retired without migration: a v3 list may be uncapped and has no pointer to
  *     a full list, so it cannot be converted honestly, and no stage has written v3 metrics. The
  *     previous golden is frozen as `golden/v3/ResearcherMetrics.json` and must be rejected.
  *     No other record nests `ResearcherMetrics`, so nothing else bumps.
  *   - Validation-only changes with no wire-shape change (no version bump, 2026-10-29):
  *       - `GraphEdge` `SUPPORTED_BY` endpoints are now static graph node types only (see
  *         `EdgeType.SupportedBy`); claim (`clm:`) and evidence (`evd:`) endpoints are rejected.
  *         No stage has produced a `SUPPORTED_BY` edge, so no v3 data is invalidated.
  *       - `StableIds.runId` rejects a malformed `gitCommit` or `configHash`. `Provenance`
  *         already rejected both, so the set of valid `Provenance` payloads is unchanged.
  *   - Documentation-only clarification (no wire or validation change, no bump, 2026-10-29):
  *     `ResearcherMetrics.maximumTeamWorksUri` points to the list of one researcher in one
  *     window, never a window-wide prefix. The test fixture and `golden/ResearcherMetrics.json`
  *     were corrected to a per-researcher URI; the validation rule (absolute URI) is unchanged.
  *   - Documentation-only clarification (no wire or validation change, no bump, 2026-10-29):
  *     the `COAUTHORED_WITH` `GraphEdge` property `supportingWorksUri` (and the matching
  *     `CoauthorEdge.toGraphEdge` argument) points to the full supporting-work list of one edge
  *     ID in one window, never a window-wide prefix. The test fixture and `golden/GraphEdge.json`
  *     were corrected to a per-edge URI (`.../window=2018-2020/edge-<edge ID hex>.jsonl`). No
  *     stable ID hashes the URI, so no ID changed; `golden/CoauthorEdge.json` does not carry it.
  */
object SchemaVersions:
  final case class Entry(current: Int, supported: Set[Int])

  private val V1 = Entry(current = 1, supported = Set(1))

  /** v2 is a breaking change and v1 is retired. */
  private val V2 = Entry(current = 2, supported = Set(2))

  /** v3 is a breaking change over v2 and v2 is retired (nested `Provenance` v2). */
  private val V3 = Entry(current = 3, supported = Set(3))

  /** v4 is a breaking change over v3 and v3 is retired. */
  private val V4 = Entry(current = 4, supported = Set(4))

  val Provenance: Entry = V2
  val WorkRecord: Entry = V3
  val AuthorMention: Entry = V3
  val CanonicalResearcher: Entry = V3
  val AuthorshipRecord: Entry = V3
  val MatchDecision: Entry = V2
  val PublicationTeam: Entry = V2
  val CoauthorPairCandidate: Entry = V2
  val CoauthorEdge: Entry = V3
  val ResearcherMetrics: Entry = V4
  val Venue: Entry = V3
  val Institution: Entry = V3
  val Topic: Entry = V3
  val GraphNode: Entry = V3
  val GraphEdge: Entry = V3
  val EvidenceItem: Entry = V3
  val EvidenceBundle: Entry = V3
  val QueryPlan: Entry = V1
  val AnswerClaim: Entry = V2
  val AnswerResponse: Entry = V3
