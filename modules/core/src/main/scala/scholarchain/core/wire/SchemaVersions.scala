package scholarchain.core.wire

/** Schema-version registry and migration notes for every versioned core record.
  *
  * Policy
  *   - Every persisted or wire record carries an integer `schemaVersion`. Value objects nested
  *     inside a record (`TimeWindow`, `SupportingWork`, `ProvenanceCounter`, `GraphProperty`,
  *     `QueryStep`, `ResearcherPair`, `RecordRef`, `BlockKey`, `IdentifierClaim`,
  *     `MentionTeamMember`, `MentionPairEnd`) are versioned by their enclosing record.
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
  *   - Stage-exchange contracts (2026-11-01). New at v1, with no earlier form to migrate:
  *     `MatchCandidate`, `BlockingKeyRecord`, `OversizeBlock`, `ExactIdentifierEntry`,
  *     `ExactIdentifierMatch`, with the enums `MatchEntityKind`, `BlockingKeyType`,
  *     `OversizeBlockDisposition`, `IdentifierType`, and `ExactMatchOutcome`. Compatible: no
  *     existing record's wire form or version changes. The new `mcand:` ID kind (tag
  *     `match-candidate/v1`) is not `referable`, so `StableRef` fields still reject it and the
  *     valid payloads of existing records are unchanged.
  *   - Validation-only change with no wire-shape change (no version bump, 2026-11-01):
  *     `Normalization.title` lowercases again after compatibility decomposition, so `™` gives
  *     `tm`, not `TM`. Without it the documented idempotence failed. A `WorkRecord` whose
  *     `normalizedTitle` held such uppercase is now rejected. No stage has written a `WorkRecord`,
  *     so no data is invalidated. Titles are hashed into no stable ID.
  *   - Pre-resolution contracts (2026-11-02). New at v1: `MentionTeamRecord`, `AuthorPaperRecord`,
  *     `MentionPairCandidate`, `SourceAttributeRecord`, `MentionInstitutionRecord`,
  *     `AbstractTextRecord`. Compatible: no existing record's wire form or version changes, and
  *     `PublicationTeam`, `AuthorshipRecord`, and `CoauthorPairCandidate` stay the resolved forms.
  *     Files written by Hadoop's interim formats (`MentionTeam`, `AuthorPaper`, `MentionPair`,
  *     `SourceAttribute`, `MentionInstitutionLink`, `AbstractText`) are not these contracts. They
  *     were never valid stage input, so there is no read path for them: the stage regenerates its
  *     output. `SourceAttribute` also changes shape, because `recordId`, `source`, and `sourceKey`
  *     move into a nested `record`. These six records enforce the embedded-provenance rule
  *     (`Rules.embeddedProvenance`).
  *   - Review and adversarial fixes (no wire-shape change, no version bump, 2026-11-02). These
  *     records and rules had never been committed or released. Local pipeline output written before
  *     them must be regenerated, because it can now fail validation:
  *       - `ExactIdentifierMatch`: two members disagree on a type only when both hold a value of it
  *         and they share none. Before, any two distinct values across all claims was a conflict.
  *         `ExactIdentifierMatch.create` also refuses a claim from a non-member.
  *       - `Normalization.doi` refuses control, format, separator, surrogate, and private-use
  *         characters in the suffix. Such a DOI would hash to its own work ID, so refusing it
  *         retires no ID that a valid DOI has.
  *       - `Checks.uri` refuses control characters. A raw space was already refused.
  *       - `Normalization.title` and `personName` remove format characters before folding, so they
  *         no longer split a token. `WorkRecord.normalizedTitle` and blocking key values change for
  *         affected text. No stable ID hashes either of them.
  *   - Lone surrogates (no wire-shape change, no version bump, 2026-11-02). `Normalization.sourceKey`
  *     and `token` refuse an unpaired surrogate. UTF-8 encodes one as `?`, so `a<D800>`, `a<DC00>`,
  *     and `a?` had one stable ID. No ID of a well-formed input changes.
  *   - Fixture correction (test data and documentation only, 2026-11-02). Goldens embedding a
  *     provenance showed run totals, against the per-record meaning documented on `Provenance`. They
  *     now show the per-record form, and only `golden/Provenance.json` shows the sidecar form.
  *     No wire shape or validation rule changed, and the frozen `golden/v1` and `golden/v3` files
  *     were not edited.
  *   - Validation-only changes by human decision (no wire-shape change, no version bump,
  *     2026-11-02). Local pipeline output must be regenerated if it fails them:
  *       - The embedded-provenance rule now also applies to `WorkRecord`, `AuthorMention`, `Venue`,
  *         `Institution`, `Topic`, `GraphEdge` of type `CITES`, `MatchCandidate`,
  *         `BlockingKeyRecord`, `OversizeBlock`, `ExactIdentifierEntry`, and `ExactIdentifierMatch`.
  *         It does not yet apply to Spark and entity-resolution outputs.
  *       - A lone surrogate is refused in `AnswerClaim.text`, `EvidenceItem.statement`, the
  *         `question` of `EvidenceBundle`, `QueryPlan`, and `AnswerResponse`, `Checks.uri`, and
  *         `Provenance` `stage`, `datasetId`, and `manifestVersion`. No well-formed input is
  *         affected, so no stable ID changes. Refusal at the hashing level is a known limitation to
  *         settle before RAG work (see `StableHash.encode`).
  *   - Repository URLs (2026-11-06, entity-resolution request). `IdentifierType` gains
  *     `repository-url` (work only), normalised by `Normalization.repositoryUrl`; DOI and arXiv
  *     URLs map to `doi` and `arxiv` through `Normalization.urlIdentifier`. Per the enum rule:
  *       - `ExactIdentifierEntry` and `ExactIdentifierMatch`: 1 -> 2, additive ({1, 2}). v1
  *         payloads decode unchanged (Phase 4 J04/J04b outputs stay valid input). A v1 payload
  *         holding `repository-url` (as `identifierType` or in a claim) is refused, because v1 did
  *         not define it. `create` now writes v2. Frozen v1 goldens:
  *         `golden/v1/ExactIdentifierEntry.json`, `golden/v1/ExactIdentifierMatch.json`.
  *       - No other record carries `IdentifierType`. `MatchCandidate`, `MatchDecision`, and every
  *         stable-ID formula are unchanged.
  *   - Title markup (2026-11-06, entity-resolution request). `Normalization.title` gains step M:
  *     it removes XML, HTML, JATS, and MathML tags (an inline tag never splits a word), decodes
  *     HTML entities, and drops inline LaTeX math delimiters, so `<u>h</u>eterogeneous` is
  *     `heterogeneous`. `WorkRecord.normalizedTitle` is checked against it, and Phase 4 Hadoop
  *     output holds normalised titles written under the old rule, so this is versioned instead of
  *     treated as validation-only:
  *       - `WorkRecord`: 3 -> 4, additive ({3, 4}); no field changes. A v3 record is validated with
  *         the old rule (`Normalization.titleV3`), so Phase 4 output still decodes; a v4 record with
  *         the new one. `normalizedTitle` of a v3 and a v4 record of the same title can differ, so a
  *         consumer must not compare normalised titles across the two versions; regenerate
  *         instead. No record nests `WorkRecord`, and no stable ID hashes a title. Frozen v3
  *         golden: `golden/v3/WorkRecord.json`.
  *       - Blocking key values derived from titles (`BlockingKeyRecord`, `MatchCandidate` block
  *         keys) change on a rerun for affected titles. Their wire forms and validation rules are
  *         unchanged, so they are not bumped.
  *   - Runtime-store contracts (2026-11-17, Phase 7). New at v1, with no earlier form to migrate:
  *     `VectorMetadata`, `RunLedgerEntry`, `ArtifactRecord`, with the enums `VectorDocumentType`
  *     and `RunStatus`, and the non-referable `vec:` ID kind (tag `vector-key/v1`,
  *     `StableIds.vectorKey`). Compatible: no existing record's wire form, version, or valid
  *     payload set changes, because `StableRef` fields still reject the new prefix. Unknown
  *     fields are ignored on decode, as for every other record.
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

  /** v4 is additive over v3 (title step M); v3 stays readable under the v3 title rule. */
  val WorkRecord: Entry = Entry(current = 4, supported = Set(3, 4))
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
  val MatchCandidate: Entry = V1
  val BlockingKeyRecord: Entry = V1
  val OversizeBlock: Entry = V1

  /** v2 is additive over v1 (`repository-url`); v1 stays readable without it. */
  val ExactIdentifierEntry: Entry = Entry(current = 2, supported = Set(1, 2))

  /** v2 is additive over v1 (`repository-url`); v1 stays readable without it. */
  val ExactIdentifierMatch: Entry = Entry(current = 2, supported = Set(1, 2))
  val MentionTeamRecord: Entry = V1
  val AuthorPaperRecord: Entry = V1
  val MentionPairCandidate: Entry = V1
  val SourceAttributeRecord: Entry = V1
  val MentionInstitutionRecord: Entry = V1
  val AbstractTextRecord: Entry = V1
  val VectorMetadata: Entry = V1
  val RunLedgerEntry: Entry = V1
  val ArtifactRecord: Entry = V1
