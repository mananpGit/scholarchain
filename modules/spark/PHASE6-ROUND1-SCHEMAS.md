# Phase 6 Round 1: table schemas and decisions

Owner: spark-engineer. Code: `modules/spark/src/main/scala/scholarchain/spark/phase6/`.
Runner: `scholarchain.spark.phase6.Round1GraphBuild` (see `Round1Config.Usage`).

All tables are Parquet under `<output>/tables/<table>/`. Each table directory holds a core
`Provenance` sidecar `_provenance.json` (run ID, config hash, git commit, input and output URIs,
row count, rejected count and quarantine URI where one exists). The run manifest is
`<output>/run-manifest.json`; per-stage shuffle metrics are in `<output>/stage-metrics.tsv`; executed
physical plans are in `<output>/physical-plans.txt`.

Every mode-dependent table is partitioned by `includeProbabilisticMerges` (`false` = refined
clustering, the default; `true` = full Phase 5 clusters), so every output records the clustering
choice. Coauthor tables are also partitioned by `windowStart` and `windowEnd`.

Types: `string`, `int`, `long`, `double`, `boolean`, `array<...>`. "null" = nullable. IDs are
core stable IDs (`<prefix>:<32 hex>`) unless stated.

## Inputs (read only)

| Input | Path (relative to the configured base URI) | Read as |
| --- | --- | --- |
| Phase 5 researcher clusters | `<er-run>/resolved-entities/researcher-clusters.tsv.gz` | TSV, header checked against `cluster_id, cluster_size, mention_id, source, source_work_key, position, raw_name, orcid` |
| Phase 5 work clusters | `<er-run>/resolved-entities/work-clusters.tsv.gz` | TSV, header checked against `cluster_id, cluster_size_work_ids, work_id, source, source_work_key, doi, title` |
| Accepted decisions | `<er-run>/decisions/accepted/part-*.jsonl.gz` | core `MatchDecision` via `Wire.decode` |
| Conflict decisions | `<er-run>/decisions/conflict/part-*.jsonl.gz` | core `MatchDecision` (used only for the conflict invariant) |
| Rejected, unresolved decisions | `<er-run>/decisions/{rejected,unresolved}` | line count only |
| J09 author-mention | `<j09-run>/author-mention` | core `AuthorMention` |
| J09 author-paper | `<j09-run>/author-paper` | core `AuthorPaperRecord` |
| J09 work | `<j09-run>/work` | core `WorkRecord` |
| J09 team | `<j09-run>/team` | core `MentionTeamRecord` |
| J09 pair-candidate | `<j09-run>/pair-candidate` | core `MentionPairCandidate` (J08 coauthor slot pairs) |
| J09 venue, topic, institution | `<j09-run>/{venue,topic,institution}` | core `Venue`, `Topic`, `Institution` |
| J09 enrichment-mention-institution | `<j09-run>/enrichment-mention-institution` | core `MentionInstitutionRecord` |

Every JSON line is decoded and validated by core's codec; a line that core rejects fails the run
(invariant `core-decode-errors.<table>`).

## Decisions made in Round 1

1. **Match path.** The single `rulesFired` entry starting with `path:`, read with
   entity-resolution's `MatchPath` vocabulary. Zero entries, more than one, or an unknown name is a
   hard invariant failure (`decision-path-rule`). The part-file name is kept only as an audit column.
2. **Record kind.** From the `sourceId` prefix: `mnt:` researcher mention, `work:` work. The
   `targetId` must have the same prefix.
3. **Dedupe.** Accepted rows are deduplicated per kind on `(least(sourceId, targetId),
   greatest(sourceId, targetId))`. If duplicates carry different paths the lowest `MatchPath.order`
   wins (exact-id > deterministic-bibliographic > probabilistic > llm-adjudicated); such pairs have
   `pathConflict = true` and are counted separately.
4. **Refined researcher clustering (default).** Inside each Phase 5 cluster, connected components
   over accepted pairs whose kept path is exact-id or deterministic-bibliographic. Pairs whose two
   ends are in different Phase 5 clusters are never used. A mention with no remaining pair is a
   singleton. With `includeProbabilisticMerges = true` all accepted intra-cluster pairs are used,
   which must reproduce the Phase 5 clusters exactly (invariant `phase5-clusters-reproduced`).
   Accepted pairs not used for merging are kept in `possible_same`.
5. **Researcher ID.** Core `StableIds.researcherId` of the anchor chosen by core
   `selectResearcherAnchor` over the members' ORCID iDs and `(source, sourceAuthorKey)`. Core has no
   rule for a component with no such anchor, or for two components that select the same anchor. Both
   use the fallback anchor `(source of the key mention, key mention ID)`, flagged in `anchorKind`
   (`mention-fallback-no-anchor`, `mention-fallback-shared-anchor`). This is an open contract
   question for domain-engineer.
6. **Canonical Work ID.** From Phase 5 `work-clusters.tsv.gz` only: one canonical work per work
   cluster, ID = the smallest member `work:` ID. A work cluster holds every source record of one
   DOI-anchored work ID (Hadoop resolves those by identity; there is no decision for them) and the
   accepted work pairs that Phase 5 merged. Accepted work pairs are not used to build works; they are
   cross-checked against the clusters and their placement is reported
   (`work.links.byPathAndPhase5Placement`). An accepted pair that Phase 5 refused to merge stays
   unmerged.
7. **Work year.** The earliest year among the canonical work's source records; null when none has
   a year. `years` keeps every distinct year and `yearConflict` flags disagreement.
8. **SupportingWork.year and undated works.** Core `SupportingWork.year` is `Int`. No core change is
   needed in Round 1: windowed edges only ever contain dated works, so every element of a windowed
   supporting-work list has a year. The full (unwindowed) pair-work list is the Spark table
   `coauthor_pair_work` with a nullable `year`. Undated works are in no window and are counted
   (`coauthor.undatedPairWorkRowsExcluded`, `coauthor.undatedWorksExcluded`). No sentinel year is
   used anywhere.
9. **Coauthor pairs.** From J09 `pair-candidate` = core `MentionPairCandidate` (Hadoop J08
   CoauthorPairExpansion): two author positions on one source work. These are real coauthorships.
   Entity-resolution candidates (`MatchCandidate`, J06b `match-candidates`, J06a `keyed-pairs`) are
   not used. Completeness is checked twice: the pair count equals the sum of n(n-1)/2 over J07 teams,
   and the pair set equals a distributed self-join of author-paper on `(source, sourceWorkKey)`.
10. **Pair identity and aggregation.** Each source pair is mapped to canonical researchers and the
    canonical work. Both ends on one researcher = self-pair, dropped and counted. The pair is stored
    as `(lowResearcherId, highResearcherId)` with `low < high` (core `ResearcherPair` order). Several
    source pairs of one canonical work (for example the DBLP and OpenAlex records of one DOI) are one
    joint publication.
11. **Windows.** Inclusive `[windowStart, windowEnd]` on the canonical work year; configured with
    repeated `--window START-END`. Round 1 ran 1000-2027 (all dated years allowed by the Hadoop
    year bounds), 2011-2015, 2016-2020, 2021-2025.
12. **Weight.** `weight = jointPublicationCount` in the window (as double).
13. **Representative works.** Core's rule: year ascending, then work ID ascending, first `cap`
    (default 5). The full list is in `coauthor_supporting_work`; `supportingWorksUri` points at the
    edge's own rows: `<tables>/coauthor_supporting_work/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#edgeId=<edge ID>`.
14. **Quarantine.** Rows that point at a missing node go to a `*_quarantine` table with
    `quarantineReason`; nothing is dropped silently.

## Mode-independent tables

### `venue`, `topic`, `institution`
The decoded J09 records, one row per node. Key: `venueId` / `topicId` / `institutionId` (unique,
checked). Not partitioned.

- `venue`: venueId string, source string, sourceVenueKey string, name string, acronym string null, inputRunId string.
- `topic`: topicId string, source string, sourceTopicKey string, name string, parentTopicId string null, inputRunId string.
- `institution`: institutionId string, source string, sourceInstitutionKey string, name string, rorId string null, countryCode string null, inputRunId string.

### `work_member`
workId string (member `work:` ID, key), phase5WorkClusterId string (`wcl:`), canonicalWorkId string.

### `accepted_link`
Deduplicated accepted pairs. Partition: `kindPartition` (`researcher` | `work`).
kind string, lowId string, highId string (key: kind, lowId, highId), matchPath string, rowCount long,
distinctPathCount long, paths array<string>, decisionIds array<string>, pathConflict boolean.

### `published_in`, `has_topic` (+ `_quarantine`)
- `published_in`: workId string, venueId string, edgeId string (core `PUBLISHED_IN` edge ID, key).
- `has_topic`: workId string, topicId string, edgeId string (core `HAS_TOPIC` edge ID, key).
- quarantine: the same IDs plus quarantineReason string (`missing-venue` / `missing-topic`).

## Mode-dependent tables (partition `includeProbabilisticMerges`)

### `researcher`
Key: researcherId.

| Column | Type | Notes |
| --- | --- | --- |
| researcherId | string | `res:`; core formula |
| componentCount | long | must be 1 (invariant `researcher-id-unique`) |
| refinedKey | string | smallest member mention ID |
| phase5ClusterCount | long | must be 1 |
| phase5ClusterId | string | `rcl:` |
| anchorKind | string | `orcid`, `source-author-key`, `mention-fallback-no-anchor`, `mention-fallback-shared-anchor` |
| anchorSource | string | source wire name |
| anchorKey | string | normalised key |
| displayName | string | most frequent raw name, ties by smaller name |
| mentionCount | long | |
| mentionIds | array<string> | sorted |
| componentsSharingAnchor | long | > 1 when the primary anchor was shared |
| invalidAnchorCount | long | anchors core refused to normalise |
| orcid | string null | set only when the anchor is an ORCID iD |
| workCount | long | distinct canonical works (AUTHORED) |
| datedWorkCount | long | of which have a year |
| institutionIds | array<string> | from `affiliated_with` |

### `resolves_to`
One row per mention (key mentionId). mentionId, workId (source `work:` ID), source, sourceWorkKey,
position int, rawName, orcid null, sourceAuthorKey null, researcherId, phase5ClusterId, refinedKey,
componentSize int, edgeId (core `RESOLVES_TO`), resolution (`singleton` | `merged`).

### `work`
Key: workId (canonical).

| Column | Type | Notes |
| --- | --- | --- |
| workId | string | canonical `work:` |
| phase5WorkClusterId | string | `wcl:` |
| memberWorkIds | array<string> | |
| sourceRecords | array<struct<workId, source, sourceWorkKey>> | |
| sourceRecordCount | long | |
| title | string | title of the smallest (workId, source, sourceWorkKey) record |
| dois | array<string> | |
| years | array<int> | every distinct source year |
| venueIds, topicIds, sources | array<string> | |
| year | int null | earliest source year |
| yearConflict | boolean | |
| maxSourceTeamSize | int null | largest J07 team over the source records |
| mentionCount | long null | sum of team sizes over the source records |
| teamRecordCount | long null | |
| distinctResearcherCount | long | canonical researchers on the work (per-work author count) |
| researchersExceedLargestSourceTeam | boolean null | true when the work has more researchers than its largest source team (unmerged cross-source mentions) |

### `authored` (+ `authored_quarantine`)
One edge per (researcherId, workId); key edgeId (core `AUTHORED`). Written hash-partitioned by
researcherId and sorted by (researcherId, workId) inside each file, so a per-researcher work list
is a range scan.

researcherId string, workId string (canonical), year int null, mentionIds array<string>,
mentionCount long, slots array<struct<source, sourceWorkKey, position int, mentionId>>,
sourceRecordCount long, minPosition int, multipleSlotsOnOneSourceRecord boolean, edgeId string.

Quarantine: the author-paper row (mentionId, sourceWorkId, source, sourceWorkKey, position,
researcherId null, canonicalWorkId null, year null, workExists null) plus quarantineReason
(`missing-researcher`, `missing-work`, `missing-researcher-and-work`).

### `affiliated_with` (+ `_quarantine`)
researcherId, institutionId, mentionIds array<string>, edgeId (core `AFFILIATED_WITH`). Quarantine:
mentionId, institutionId, quarantineReason.

### `possible_same`
Accepted researcher pairs that this mode did not merge. lowMentionId, highMentionId, matchPath,
reason (`probabilistic-not-merged`, `llm-adjudicated-not-merged`, `cross-phase5-cluster`),
decisionIds array<string>, lowResearcherId, highResearcherId, sameResearcher boolean (true when the
two mentions ended in one researcher through other pairs), lowPhase5ClusterId, highPhase5ClusterId.

### `coauthor_pair_work` (+ `coauthor_pair_quarantine`)
Full, unwindowed supporting-work list. Key: (lowResearcherId, highResearcherId, workId).
lowResearcherId string, highResearcherId string, workId string (canonical), year int null,
sourcePairRows long (source pairs aggregated), maxSourceTeamSize int, sources array<string>.

### `coauthor_edge`
Partition: includeProbabilisticMerges, windowStart int, windowEnd int. Key: edgeId (core
`COAUTHORED_WITH` edge ID of pair, window, policyVersion).

lowResearcherId string, highResearcherId string, jointPublicationCount long,
firstCollaborationYear int, lastCollaborationYear int, representativeWorkIds array<string>,
policyVersion string, weight double, edgeId string, supportingWorksUri string.

### `coauthor_supporting_work`
Partition: includeProbabilisticMerges, windowStart, windowEnd. One row per (edge, work):
lowResearcherId, highResearcherId, workId, year int (never null here), edgeId.

## What Round 2 can compute without rereading raw inputs

- Per-work author count: `work.distinctResearcherCount` (and `maxSourceTeamSize`, `mentionCount`).
- Per-researcher work list: `authored` filtered by researcherId (files are sorted by researcherId).
- Per-researcher, per-window publication counts: `authored.year` with the same inclusive window rule.
- Coauthor degree and weights per window: `coauthor_edge`.
