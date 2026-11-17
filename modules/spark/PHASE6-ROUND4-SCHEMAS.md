# Phase 6 Round 4: window comparison, summaries, export (jobs 9, 10, 11)

Owner: spark-engineer. Code: `modules/spark/src/main/scala/scholarchain/spark/phase6/`
(`Round4Config`, `Round4Exports`, `WindowComparison`, `Summaries`, `SummaryTables`, `ExportLayout`).
Runner usage: `Round4Config.Usage`. Tests: `Round4Suite`.

## Inputs

Only earlier Phase 6 outputs, each identified by run ID and the SHA-256 of its `run-manifest.json`
(checked before anything is read, status must be `COMPLETE`; the round-2-flagged and Round 3
manifests must name the same upstream runs):

| Input | Tables read (explicit schema, checked against the Parquet footer without nullability; row count must equal the input manifest) |
| --- | --- |
| `round-1` | researcher, work, authored, coauthor_edge, coauthor_supporting_work, possible_same, topic, institution, venue, has_topic, published_in, affiliated_with, resolves_to, work_member |
| `round-2-flagged` | researcher_metrics (with the Step 0 flags), researcher_max_team_work, component, researcher_component |
| `round-3` | community, researcher_community, researcher_bridge, cross_community_edge, benchmark_pair, path_hop, path_length_sample |

Source records (names, titles, DOIs, venues, topics, institutions) are read through the Round 1
tables built from the Phase 5 ER run and the Hadoop J09 export; the raw files are not reread. Their
URIs and run IDs are copied into the Round 4 manifest (`sourceRecords`).

`possible_same` is read only to prove that no exported edge is a possible-same link. It is never an
edge, never merged, and never exported.

## Output layout

```
round-4/
  run-manifest.json  stage-metrics.tsv  physical-plans.txt  commands-and-exit-codes.txt  full-run-N.log
  tables/<job 9 and job 10 table>/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>/  (+ _provenance.json)
  export/
    export-manifest.json
    load-manifests/{neptune,dynamodb,s3Vectors,s3}.json
    primary-refined/<table>/includeProbabilisticMerges=false/windowStart=<s>/windowEnd=<e>/  (+ _provenance.json)
    secondary-full/<table>/includeProbabilisticMerges=true/windowStart=<s>/windowEnd=<e>/   (+ _provenance.json)
```

## Windows

- Comparable (peer) windows: 2011-2015, 2016-2020, 2021-2025. They are disjoint.
- Baseline: 1000-2027. It contains the peers and is never compared as a peer. It appears only in
  `window_profile` (role `baseline (contains the comparable windows; not a peer period)`) and in
  `window_baseline_share` (containment, `comparisonKind = containment in the baseline (not a peer comparison)`).
- `Round4Config.validateWindows` refuses a configuration that lists the baseline as a peer, or peers
  that overlap or leave the baseline. `peerPairs` yields only peer pairs (earlier window first). The run
  checks again (`peer-comparison-excludes-baseline`, `peer-comparison-windows-are-comparable`).

## Job 9: window comparison

### Why overlap and not ID equality

A component ID is the smallest researcher ID of the component in that window. A community ID is the
label that won label propagation in that window. Both are window-local names: one group can carry
another ID in the next window (its smallest member left, or another label won), and one ID can name
a different member set. Equal IDs therefore say nothing about continuity. Groups are compared by
their members (`WindowComparison`). The run also counts, per comparison, how many window-A group IDs
are reused as IDs in window B (`groupIdsAlsoUsedInB`) and how many of those name a different member
set (`groupIdsAlsoUsedInBWithOtherMembers`), as evidence of why ID equality would mislead.

### Inclusion rules (stored per row in `inclusionRule`)

| kind | A side / B side | intersection |
| --- | --- | --- |
| `researchers` | researchers with at least one work in the window (a `researcher_metrics` row of that window; flagged rows included) | present in both windows |
| `coauthor-pairs` | `(lowResearcherId, highResearcherId)` pairs with a `coauthor_edge` in the window; pairs are compared, not edge IDs (an edge ID hashes its window) | pair has an edge in both windows |
| `coauthor-pairs-retained` | as above, restricted to pairs whose two researchers are present in both windows | as above |
| `component` | only researchers present in both windows; each side's components restricted to them | member overlap (contingency table) |
| `community` | only researchers present in both windows; each side's communities restricted to them (approximate, algorithm-dependent) | member overlap (contingency table) |

Researchers in one window only are turnover and are reported by the `researchers` row; they take
no part in group comparison, because they cannot be kept together or split.

### Group measures

From the contingency table n(g, h) of retained researchers in group g of A and group h of B:

- `pairsTogetherA` = sum over g of C(n_g, 2); `pairsTogetherB` likewise; `pairsTogetherBoth` = sum of C(n_gh, 2).
- `shareOfAPairsKeptTogether` = pairsTogetherBoth / pairsTogetherA ("share of researchers retained together", as pairs).
- `shareOfBPairsAlreadyTogether` = pairsTogetherBoth / pairsTogetherB.
- `adjustedRandIndex`: Hubert and Arabie ARI of the two partitions of the retained researchers.
- Best match of a group: the group of the other window with the most shared retained members, then
  the higher Jaccard, then the smaller ID. Jaccard = shared / (retained size + match retained size - shared).
- `weightedBestMatchJaccardAtoB` (and `BtoA`): mean best-match Jaccard weighted by retained group size.

These are computed by pair counting on the contingency table, so no quadratic pair list is built.

### Tables (under `tables/` and exported)

- `window_profile` (key: partitions): windowRole, researchers, flaggedResearchers, coauthorEdges,
  components, largestComponentSize, singletonComponents, communitiesApproximate,
  singletonCommunities, multiMemberCommunitiesApproximate, largestCommunitySize, sourceColumns.
- `window_comparison` (key: kind, compareWindowStart, compareWindowEnd + partitions; partition window = A):
  kind, comparisonKind (`peer`), inclusionRule, compareWindowStart/End, sizeA, sizeB, intersection,
  union, jaccard, retainedShareOfA, retainedShareOfB (set kinds); retainedResearchers, groupsA, groupsB,
  pairsTogetherA/B/Both, shareOfAPairsKeptTogether, shareOfBPairsAlreadyTogether, adjustedRandIndex,
  weightedBestMatchJaccardAtoB/BtoA, groupIdsAlsoUsedInB, groupIdsAlsoUsedInBWithOtherMembers (group
  kinds); flaggedResearchersA/B, sourceColumns. Columns that do not apply to a kind are null.
- `group_best_match` (key: kind, groupId, toWindowStart, toWindowEnd + partitions; partition window =
  the from window): groupId, retainedSize, bestMatchGroupId, bestMatchRetainedSize, overlap, jaccard,
  shareKeptTogether, kind, direction (`earlier-to-later` | `later-to-earlier`), groupSize and
  bestMatchGroupSize (full sizes in their own windows), inclusionRule.
- `window_baseline_share` (partition window = the comparable window): windowResearchers,
  baselineResearchers, windowResearchersInBaselineShare (must be 1), baselineResearchersInWindowShare,
  windowCoauthorPairs, baselineCoauthorPairs, baselinePairsInWindowShare.

## Job 10: summaries

Every summary row has `facts` (array of struct name, value, sourceColumns), `summary` (text) and
`sourceColumns` (distinct, sorted). A source column is `<round>.<table>.<column>` of a read input
table. The text is assembled from fixed words and fact values only (`Summaries.build`); fixed words
may not contain digits (checked when the template is built). The run checks every row:

- `summary-number-has-source`: every digit run in `summary` occurs in some fact value.
- `summary-fact-source-known`: every fact has at least one source column and every source column is a
  column of a table that was read (`Round4Exports.knownSourceColumns`).

Missing Topic, Institution, Venue, ORCID or year values are written `not available`. Topic and
institution gaps are accepted and not filled (topics exist for 3,984 of 296,425 refined canonical
works; institutions for 12,187 of 445,088 refined researchers). The run checks that `not available`
appears exactly when the source list is empty (`not-available-when-topic-missing`,
`not-available-when-institution-missing`).

| Table | Rows | Window | Notes |
| --- | --- | --- | --- |
| `researcher_summary` | one per researcher_metrics row (all windows, flagged rows included and labelled) | each Round 1 window | P, C, T, A, M, W, component size, coreness, community (only named as a community when size >= 2, and called approximate), participation coefficient, ORCID, institutions, topics of the researcher's works in the window, core-contract flag text |
| `community_summary` | one per community with communitySize >= 2 | each Round 1 window | starts with "Approximate community (label propagation; membership and the number of communities depend on the algorithm and are not exact)". Singletons are not groups and get no summary (their count is in the manifest, `job10.singletonCommunitiesWithoutSummary`). Top members by weighted degree, flagged-member count, top topics and institutions of the members |
| `paper_summary` | one per canonical work with a year in the baseline window | baseline (filing only) | title, year, venues, topics, DOIs, sources, distinctResearcherCount, maxSourceTeamSize (the team size used by the metrics), the cross-source flag, first authors by position |
| `topic_summary` | one per topic and mode | baseline (filing only) | works carrying the topic, their researchers, first and last year, with the coverage caveat |
| `path_summary` | the 20 Round 3 benchmark pairs per mode | 1000-2027 (the Round 3 path window) | found paths list every hop with its coauthor edge ID, supporting-work count and earliest supporting work; the 3 cross-component pairs say "no path, because the two researchers are in different connected components (...); no path search was run for this pair" |

Other columns: the entity key (researcherId, communityId and communitySize, workId, topicId, or
pairId, kind, source, target, status, length), the metrics-flag columns, and the partitions.

## Communities: limits of the method (human decision, Round 3)

The modified synchronous label propagation (self vote = 1.0 x the node's largest incident edge
weight, ties to the smallest label) was accepted. Its limits:

- No general convergence guarantee. Synchronous label propagation can oscillate. The scaled self vote
  removed the observed oscillation, and every Round 3 mode and window converged under the 50-iteration
  cap. That is an observation about this data, not a guarantee. A non-converged run keeps the last
  state and is reported as a soft failure.
- Community counts are approximate and algorithm-dependent. There is no resolution parameter and no
  global objective (this is not modularity), and the smallest-label tie-break biases towards small IDs.
- Singleton communities (20,881 in false/1000-2027) exceed singleton components (14,684). Measured
  in Round 5a (`tools/Round5aCheck` on the round-4 export, refined mode, window 1000-2027): of the
  20,881 singleton communities, 14,684 are singleton components, 4,397 are degree-1 researchers
  inside a multi-member component, and 1,800 have degree 2 or more inside a multi-member component.
  So degree-1 nodes are 4,397 of the 6,197 excess singletons (measured). The update rule suggests
  why: a degree-1 node's self vote (1.0 x its only edge weight) ties the neighbour's vote, and the
  tie goes to the smaller label. That mechanism is likely but was not checked node by node. The
  other 1,800 are nodes of degree 2 or more whose own label beat or tied every neighbouring label
  at convergence. Their cause was not measured further. Singletons are never presented as groups.
- `GraphIteration.truncate` (statistics truncation after checkpoints) was accepted.

## Job 11: export

### Roles

- `primary-refined` = `includeProbabilisticMerges = false` (refined clustering). This is the primary export.
- `secondary-full` = `includeProbabilisticMerges = true` (full Phase 5 clusters including
  probabilistic merges), labelled secondary in every row (`exportRole`) and in the manifest.

### Required columns on every exported table

`includeProbabilisticMerges`, `windowStart`, `windowEnd` (partitions), `exportRole`, `windowed`, and
the metrics-flag columns:

| Column | Type | Meaning |
| --- | --- | --- |
| coreContractViolation | boolean null | for one researcher: that researcher's flag; for two (edges, hops, benchmark pairs): either is flagged; for groups (components, communities, works, topics): any member is flagged. Null when no researcher of the row has a `researcher_metrics` row in this mode and window, or the row holds no researcher |
| brokenRules | array<string> null | union of the broken core rule names (null as above; null on the job 9 aggregate tables) |
| flaggedResearcherCount | long null | researchers of the row whose metrics are flagged |
| metricsFlagScope | string | what the flag refers to in this table, or `not applicable: ...` |

Flagged rows are never dropped (`export-flagged-rows-kept`).

Unwindowed facts (`windowed = false`: nodes, AUTHORED, PUBLISHED_IN, HAS_TOPIC, AFFILIATED_WITH,
RESOLVES_TO, work_member, paper and topic summaries) are filed under the baseline window 1000-2027.
That window is a filing location, not a time filter. Their researcher flags come from the baseline
window. Mode-independent tables (venue, topic, institution, published_in, has_topic, work_member) are
written once per role.

### Exported tables

| Table | Kind | Key (+ partitions) |
| --- | --- | --- |
| researcher | node RESEARCHER | researcherId |
| work | node WORK | workId |
| venue, topic, institution | nodes | venueId, topicId, institutionId |
| authored | edge AUTHORED | edgeId |
| coauthor_edge | edge COAUTHORED_WITH (windowed) | edgeId |
| published_in, has_topic, affiliated_with | edges | edgeId |
| resolves_to | lineage (mention to researcher; mentions are not exported as nodes) | mentionId |
| work_member | lineage (source work to canonical work) | workId |
| coauthor_supporting_work | evidence for COAUTHORED_WITH | edgeId, workId |
| researcher_metrics, researcher_max_team_work | analytics (jobs 3, 4, 8) | researcherId (, workId) |
| component | analytics (job 4) | componentId |
| community (+ `isMultiMemberGroup`), researcher_community, cross_community_edge | analytics (job 6) | communityId / researcherId / edgeId |
| researcher_bridge | analytics (job 7) | researcherId |
| benchmark_pair, path_hop (+ `supportingWorksUri`), path_length_sample | evidence (job 5) | pairId / pairId, hopIndex / source, dist |
| window_profile, window_comparison, group_best_match, window_baseline_share | job 9 | see above |
| researcher_summary, community_summary, paper_summary, topic_summary, path_summary | job 10 | see above |

Not exported: `possible_same` (never an edge), `accepted_link` (ER decisions), `coauthor_pair_work`
(unwindowed; the windowed edge and supporting-work tables are exported), the Round 1 quarantine
tables (0 rows), and `researcher_component`, `researcher_coreness`, `work_team_size` (their columns
are in `researcher_metrics` and `work`).

### URIs

Export rows carry target URIs, not the local paths of the input runs. The target is
`s3a://<--export-bucket>/<--export-prefix>` (default bucket `CHANGE_ME`, a placeholder; default prefix
`scholarchain/phase-06/export` since Round 5b, `scholarchain/phase-06/round-4/export` before). The
Round 4 run of record (`run:18ca9f7e08237412eb2e9e8f28b5fcb7`, folder
`modules/spark/target/phase-06/final/round-4`; export of record `final/round-4/export/`) used
`--export-bucket scholarchainmpate372-phase6`, which is text in the rows and manifests only. The
earlier round-4-final run (Round 5b) is superseded. Nothing is uploaded and no AWS API is called.

- `coauthor_edge.supportingWorksUri` and `path_hop.supportingWorksUri`:
  `<target>/<role>/coauthor_supporting_work/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#edgeId=<edgeId>`.
- `researcher_metrics.maximumTeamWorksUri`: the same form on `researcher_max_team_work` with `#researcherId=<id>`.
- The input values are kept as `inputSupportingWorksUri` and `inputMaximumTeamWorksUri`.

**Fragment convention (human decision, Round 5a: option A, accepted).** Core's reworded
`GraphEdge.CoauthorKeys` and `ResearcherMetrics.maximumTeamWorksUri` define the value as a dataset
partition URI plus an `#edgeId=<id>` or `#researcherId=<id>` fragment. The rows of that partition
that match the fragment are the list, and their count equals `jointPublicationCount` or
`maximumTeamWorkCount`. The run checks both count rules as hard invariants
(`export-supporting-work-count`, `export-maximum-team-count`). Sorting was accepted too (A′):
`coauthor_supporting_work` is sorted by edgeId and `researcher_max_team_work` by researcherId inside
every written file (`ExportLayout.sortForExport`), so one list is one contiguous run in a file.
In the Round 5a rerun every list lies in a single file (measured: 0 lists span more than one file,
in both tables and both roles). The layout does not guarantee this, so a reader must still read
the whole partition. Path hops also carry the supporting work IDs inline (`supportingWorkIds`).

**Loader rules (human decisions, Round 5a and 5b).** The same rules are written into
`export-manifest.json` (`loaderRules`) and into every `load-manifests/<loader>.json`
(`ExportLayout.LoaderRules`):

1. `windowed = false` means no window. A loader reads such a row as window None, and its
   `windowStart`/`windowEnd` (1000-2027) only say where it is filed. Its edge ID is core
   `StableIds.graphEdgeId(type, from, to, None, None)`, checked for every unwindowed edge table
   (`export-unwindowed-edge-id`).
2. Load the primary role (`primary-refined`) only, or load the two roles into separate stores or
   graphs.
3. A mode property alone is not enough. The same node or edge ID (a researcherId, a COAUTHORED_WITH
   edgeId) exists in both roles with different values, and in a store keyed by ID one ID can hold
   only one value. (This replaces the Round 5a wording, which allowed a single store with a mode
   property.)
4. A reader that follows a `supportingWorksUri` or `maximumTeamWorksUri` filters the partition by
   the fragment key, checks that the number of rows equals the owning row's `jointPublicationCount`
   or `maximumTeamWorkCount`, and rejects the list if not.

### Loaders (BLOCKED-ON storage-engineer)

Checked, read-only: `modules/storage/src/main/scala/.gitkeep` and `modules/storage/src/test/scala/.gitkeep`
(storage holds no source), and in core `model/Graph.scala` (GraphNode and GraphEdge JSON record
contracts, not a bulk-load format), `model/Enums.scala` (node and edge labels), `ids/StableIds.scala`
(edge ID as the upsert key), `model/Rag.scala` (no vector or embedding record),
`resources/reference.conf` and `config/ConfigKeys.scala` (bucket, endpoint, table and index names are
`CHANGE_ME` placeholders only). No loader format is defined, so none is invented here.

| Loader | Status | storage-engineer must define |
| --- | --- | --- |
| Neptune | BLOCKED-ON storage-engineer | bulk-load format (Gremlin or openCypher CSV) and column-to-property mapping; vertex and edge tables; how windowed COAUTHORED_WITH edges and the two modes are separated; how supportingWorksUri and flags are stored; whether AUTHOR_MENTION vertices are loaded |
| DynamoDB | BLOCKED-ON storage-engineer | key design and attribute names; which records are stored; item-size handling for list attributes |
| S3 Vectors | BLOCKED-ON storage-engineer | embedding model and dimension (rag.embedding-model-id is CHANGE_ME); vector key and metadata keys; which text is embedded (the summary column is the candidate); chunking and chunkId mapping |
| S3 | generic Parquet export only; adapter BLOCKED-ON storage-engineer | curated-bucket key layout, or acceptance of `<prefix>/<role>/<table>/<partitions>`; whether both roles are uploaded |

`export/export-manifest.json` lists every exported table per role (kind, key, rows, Parquet files,
content hash, local and target URI, columns), the excluded tables, the loader status and the URI
convention. `export/load-manifests/<loader>.json` holds the per-loader status and candidate tables.

## Invariants (all in `run-manifest.json`)

Hard: input manifest SHA-256, run ID, status and cross-references; input schemas and row counts;
windows are Round 1 windows; comparable windows inside the baseline (researchers and coauthor
pairs); contingency size = researchers in both windows; best-match overlap and Jaccard bounds; every
source column known; no singleton community summary; community summaries labelled approximate;
`not available` exactly when data is missing; 20 path summaries per mode; no-path summaries =
cross-component pairs; every exported table has the required columns; exported rows = input rows;
export keys unique; every exported path hop and cross-community edge is a coauthor edge of its mode
and window; no dangling references (AUTHORED, COAUTHORED_WITH, PUBLISHED_IN, HAS_TOPIC,
AFFILIATED_WITH, RESOLVES_TO, metrics, supporting works, path hops, summaries); export URIs under the
target with the row's own fragment; flagged metrics rows kept. Added in Round 5a:
`export-supporting-work-count` (supporting-work rows per edgeId, mode and window =
jointPublicationCount, and no supporting row without an edge), `export-maximum-team-count`
(researcher_max_team_work rows per researcherId, mode and window = maximumTeamWorkCount, and no list
row without a metrics row), and `export-unwindowed-edge-id` (per unwindowed edge table: edgeId = core
no-window edge ID). Added in Round 5b: `export-written-no-possible-same-edge` (below),
`provenance-input-uris-counted` and `provenance-input-record-count` (below).

### Construction guards (Round 5b, review finding M6)

These checks run, but on a run into a fresh output folder they cannot fail on the data, because the
code builds the property they test. The manifests list them under `constructionGuards` (with
`whyItCannotFail`), apart from `invariants`, and `invariantTotals` counts them separately
(`constructionGuardPass`/`Fail`). A failing guard still fails the run. The registry is
`ConstructionGuards`.

**Fresh-folder dependency (Round 5c, finding R1).** Guards marked "fresh folder" below run on tables
that `TableIO.writeAndReadBack` (TableIO.scala:18-19) re-reads from the whole output directory.
Under dynamic partition overwrite, partitions left in a reused folder by an earlier run (another
mode, window or role) would be read back too, and these guards could then fail. Every run of record
writes into a new folder (`final/<round>`), so on those runs they cannot fail.

| Guard | Round | Why it cannot fail |
| --- | --- | --- |
| `no-possible-same-table-exported` | 4 | counts names in a fixed table list without possible_same |
| `export-edge-is-coauthor-edge` (scope `<role>/coauthor_edge` only) | 4 | the exported coauthor_edge is the input coauthor_edge plus columns (fresh folder) |
| `no-possible-same-edge` (scope `<role>/coauthor_edge` only) | 4 | a subset of the previous guard on the same rows (fresh folder) |
| `export-role-matches-mode` | 4 | each role is written from rows filtered to its mode (fresh folder) |
| `baseline-not-a-peer-window` | 4 | `Round4Config.parse` already refuses such windows |
| `peer-comparison-excludes-baseline`, `peer-comparison-windows-are-comparable` | 4 | rows are built only from `Round4Config.peerPairs` (fresh folder) |
| `summary-number-has-source` | 4 | `Summaries.Words` refuses digits, and Value and Counted parts are fact values. The Computed parts (path outcome and hop text, `SummaryTables.path`) are built from the same pair and hop columns as the path facts and hop facts, so it can fail only if that code builds hop text from a column that is not also a fact. It tests code consistency, not data |
| `flagged-rows-kept` | 2 | `flagCoreContract` maps each row to one row; the check compares the in-memory flagged frame's count with the node count |
| `degree-equals-distinct-coauthors` | 2 | both sides come from the same edge rows |
| `coauthor-canonical-order` | 1 | pairs are stored with least/greatest |
| `path-hop-not-possible-same-only` | 3 | a subset of `path-hop-is-coauthor-edge` |

The same names on `path_hop` and `cross_community_edge` scopes are real checks, because those rows
come from Round 3, not from the export's own coauthor_edge.

**Real check that replaces them: `export-written-no-possible-same-edge`.** After the export is
written, the run re-reads the written Parquet files of `coauthor_edge`, `path_hop` and
`cross_community_edge` from disk by path, with an explicit schema. It then finds the rows whose
canonical researcher pair is a possible-same pair of the mode, and keeps those that are not an input
coauthor edge (same edgeId, pair, mode and window). A coauthor pair can also be a possible-same pair:
two researchers who wrote together and were also proposed as one person. Those rows are real edges
and not violations; their count is in the manifest (`job11.possibleSamePairsAlsoCoauthorPairs.<mode>`).
`Round5bSuite` plants a possible-same pair in a written file and requires the check to find it.

**Readback guard (Round 5c, finding R2): `export-written-edge-readable`.** An explicit-schema read of
a column that is missing or renamed returns nulls, so the check above could pass vacuously. The run
therefore re-reads the same written files the same way (`ExportChecks.writtenEdgeReadback`). It
requires 0 rows with a null end or a null `edgeId`; that half is a real check. It also requires the
re-read row count to equal `exportedRows`, but `exportedRows` is itself a count of a read-back of the
same written files (`TableIO.writeAndReadBack`, `Round4Exports.scala:1735`, stored at `:1739`), so
that half compares two reads of the same files and is not an independent count. Real row
non-vacuity comes from `export-rows-equal-input` (`Round4Exports.scala:1771-1780`), which compares
the exported rows with the input rows of the mode.
`Round5cSuite` writes the rows with a renamed column and requires the readback to report them.

**The 162 / 199 pairs (Round 5c item 8, report only; `tools/PossibleSameCoauthorPairs`, read-only on
round-1 and the J09 pair-candidate records decoded through core).** These are the researcher pairs that
are both a possible-same pair and a genuine coauthor pair:

| Mode | Pairs | Share an ORCID (any mention) | Share a source author key (any mention) | Share both | Equal to one of the 20 same-author-key slot pairs |
| --- | --- | --- | --- | --- | --- |
| refined (false) | 162 | 2 | 6 | 2 | 5 |
| full (true) | 199 | 7 | 13 | 7 | 12 |

- The 20 J09 slot pairs whose two positions share a source author key (`pairs.sameAuthorKeyPairs`)
  map, in both modes, to 20 pairs of two different researchers that are all coauthor edges. 5
  (refined) and 12 (full) of them are possible-same pairs.
- jointPublicationCount (1000-2027), refined: 1: 84, 2: 42, 3: 15, 4: 6, 5: 5, 6: 3, 7: 2, 8: 1,
  10: 1, 13: 1, 16: 1, 29: 1.
- Full: 1: 108, 2: 48, 3: 20, 4: 4, 5: 9, 6: 2, 7: 2, 8: 1, 10: 1, 16: 1, 19: 1, 27: 1, 29: 1.
- No data or code behaviour was changed because of these counts.

### Provenance sidecars (Round 5b, findings M1 and M3)

- **Identity (M1, human decision: no change to the run-ID hash).** The run ID hashes the stage, git
  commit, dataset, manifest and config hash. The output URI is not in it, so two runs with the same
  configuration into different folders share a run ID (round-4 and round-4-rerun both have
  `run:2b6c587ab9776e2d9204fe059e3d7f38`). Provenance therefore cites a run by run ID plus the
  SHA-256 of its `run-manifest.json` plus its output folder.
- **inputUris and inputRecordCount: one rule in every round (Round 5c, findings R3, R4, R6).**
  - `inputUris` is every input the run reads. That covers identity evidence (upstream run manifests;
    in Round 1 the three upstream `_provenance.json` sidecars) and every record input. Every sidecar
    of a run lists the same run-level `inputUris`. Round 1 sidecars therefore no longer carry
    per-table lists; the Round 1 manifest keeps each table's main inputs as a lineage note
    (`table.<name>.mainInputs`).
  - `inputRecordCount` is the number of records of every record input in `inputUris`: Parquet
    rows, JSON lines, or TSV lines minus the header. It is counted on the whole input as stored,
    before any mode filter (Round 4 counts each table before it filters to the requested modes).
  - Inputs now listed that were not before: Round 1's `coauthor_edge`, `coauthor_supporting_work`,
    `possible_same` and `researcher` sidecars now list every input the run reads, including
    author-mention, researcher-clusters, decisions/accepted, work-clusters, work and author-paper.
    Round 2 lists `coauthor_supporting_work`, and for a rerun the previous Round 2 manifest and its
    six tables, which it counts against the previous manifest (`previous-round2-rows.<table>`).
  - **Input ledger** (`InputLedger`). Every read goes through a recording point: the runners' table
    and manifest readers, `Decode.lines`, `Inputs.decisions`, `Inputs.erTsv`, and Round 1's sidecar
    reader. At the end of the run, `ProvenanceCounts.audit` records these hard invariants:
    - `provenance-inputs-declared`: read but not in `inputUris`;
    - `provenance-inputs-read`: in `inputUris` but never read;
    - `provenance-input-uris-counted`: a listed record input with no recount;
    - `provenance-checked-equals-recount`: the run's own count of an input differs from a fresh
      recount from storage;
    - `provenance-input-record-count`: a written sidecar, read back, whose `inputRecordCount`
      differs from the fresh recount, or whose `inputUris` differ from the declared list.
  - The recount is a separate read of each input (`InputLedger.recount`), so the check is not
    circular (finding R4). The Round 5b per-table check, which compared the written value with the
    same in-memory variable, is removed.
- **Regenerated (Round 5c).** Every round was regenerated from the final code into
  `target/phase-06/final/{round-1,round-2,round-2-flagged,round-3,round-4}`. The older folders keep
  their old sidecars (`inputRecordCount = 0` in round-1, round-2, round-2-flagged, round-3, round-4
  and round-4-rerun; per-table lists in round-1). They are superseded but kept read-only.
- **--git-dirty (M2)** is now a required `true|false` flag in every round's configuration. A missing
  or other value is an error. Every Phase 6 run so far recorded `gitDirty = true`; the code stays
  uncommitted until the human's single commit.

### SQL mode and coreness (Round 5b, finding M7)

`KCore.hIndex` treats a missing neighbour list as empty, so an isolated node has coreness 0 whatever
`spark.sql.ansi.enabled` is. Before the fix, with ANSI off, `size(null) = -1` (legacy `sizeOfNull`)
gave an isolated node coreness -1, which `coalesce` did not catch. `KCore.violations` now also
reports coreness below 0 or null. The Round 4 manifest records `sparkSqlAnsiEnabled` and
`sparkSqlLegacySizeOfNull`. **round-2-flagged was produced with ANSI on** (the Spark 4 default),
where `size(null)` is null and the old `coalesce` gave 0: it has coreness 0 for its 14,684 isolated
nodes (false/1000-2027). Round 2 was not rerun, so the code that produced round-2-flagged differs
from the current code: the old `hIndex` without the empty-list rule and the old violations check
without the negative-value rule. The results are the same under ANSI on. With ANSI off, all 66
sparkAnalytics tests pass on the current code, so no other test result depends on the ANSI setting.

### Spark API use (Round 5b finding M5 accepted; corrected in Round 5c, finding R5)

**Instruction compliance.** The six files below use the RDD API, which departs from the Round 1
instruction "use the DataFrame API". They do not break its other clause: no case-class `Encoder`s
and no `spark.implicits._` are used anywhere. Implicit derivation is used only where the Scala
compiler supplies a `ClassTag` for RDD operations (`map`, `flatMap`, `cogroup`); there are no
`TypeTag`s, Encoders or Scala 2 reflection. Every DataFrame that the code builds itself has an
explicit `StructType` (`StructType.fromDDL` or `StructField` lists) or reuses the explicit schema of
an existing DataFrame. UDFs use the Java `UDF2`/`UDF5` interfaces with an explicit return type
(`CoreIds`).

| File:line | Use | Reason | Back to a DataFrame? | Scala binary assumption |
| --- | --- | --- | --- | --- |
| `Decode.scala:29-35, 46-53` | text lines to `RDD[String]`; core codecs map each line to `RDD[Either[Row, Row]]`, cached (`persist`, MEMORY_AND_DISK), then split into two DataFrames | decode once with core's Scala codecs, separating good rows from rejects in one pass | yes, `createDataFrame(rdd, <explicit schema>)` | **yes**: the cached blocks hold `scala.util.Either` and the core record classes. When blocks are spilled to disk or fetched by another executor, they are serialised (Kryo) and read back on another JVM, so writer and reader must use the same scala-library and core jar. One fat jar per application on the cluster gives this |
| `Inputs.scala:47` | text plus file name to `RDD[String]` for `Decode` | the decision decoder needs the part-file name next to each line | via `Decode` | none of its own: `String` only |
| `RefinedClustering.scala:162-176` | `memberRdd.cogroup(edgeRdd)` keyed by Phase 5 cluster ID; per-cluster union-find and core anchor selection | plain Scala per cluster in one task, without collecting to the driver | yes (`Row`s with an explicit schema) | **yes**: the cogroup shuffle moves tuples, the case class `Member` and `Option`s between JVMs, serialised with Kryo, so every executor must run the same scala-library and the same compiled `Member` class |
| `CollaborationStats.scala:167` | `metrics.rdd.map` adding core's broken-rule list | core `ResearcherMetrics.validateWithCap` is Scala code applied per row | yes, `createDataFrame(rows, <explicit schema>)` | narrow-only (no shuffle): `Row`s with `Seq[String]` values cross only the Spark SQL boundary on the same executor |
| `Round1GraphBuild.scala:1282, 1303` | `rdd.flatMap` to core contract failures (`contractFailures`, `rFailures`) | core `CoauthorEdge` and `CanonicalResearcher` validation per row | **no**: they stay `RDD[String]` and are only counted and sampled (`count`, `take`) to the driver | Strings only, no shuffle; the sampled results reach the driver as arrays of `String`, which do not depend on the Scala version |
| `GraphIteration.scala:55` | `createDataFrame(df.rdd, df.schema)` | drops inherited plan statistics after a checkpoint (accepted in Round 3) | yes, with the same schema | none: Spark `Row`s only |

In short: two uses (Decode's cache and RefinedClustering's cogroup) carry Scala library objects
between JVMs, so they require one scala-library on the cluster. The fat jar bundles scala-library
2.13.18 (see "Build and runtime"), but on EMR the cluster's own scala-library 2.13.17 is loaded
first by default (`spark.driver.userClassPathFirst` and `spark.executor.userClassPathFirst` default
to `false`), so the bundled copy is shadowed. Every JVM on the cluster then uses the same version,
so the cross-JVM consistency these two uses need holds. The open risk is different: code compiled
against 2.13.18 running on 2.13.17. This is expected but unverified on EMR until Stage B. The
orchestrator ran the tests against the EMR target version (see below). No RDD code was replaced.

### Shuffle and spill figures (Round 5b, finding m1)

Both tables in this subsection come from the Round 5b run `round-4-final`, which has since been
superseded. The run of record is `modules/spark/target/phase-06/final/round-4` (Round 5c). Its
shuffle, spill and longest-stage figures are in `modules/spark/PHASE6-EMR-RUNBOOK.md` section 7
(and section 3.3 for its `write researcher_summary` spill). Do not quote the figures below as the
run of record's.

| Run | Shuffle read | Shuffle write | Longest stage |
| --- | --- | --- | --- |
| round-4 | 17.35 GB | 17.25 GB | 107 s |
| round-4-rerun (the Round 5a run of record) | 17.78 GB | 17.68 GB | 92 s |
| round-4-final (Round 5b) | 21.61 GB | 21.52 GB | 107 s |

round-4-final shuffles 3.84 GB more than round-4-rerun. Almost all of it is in the `job 11 export
invariants` step (2.85 GB in the rerun, 6.69 GB here), which now re-reads the written edge files for
`export-written-no-possible-same-edge` and counts the possible-same pairs that are also coauthor
pairs.

Memory spill and disk spill are separate figures (`memorySpillBytes`, `diskSpillBytes` in
`stage-metrics.tsv`) and are never added together. Earlier reports quoted "spill 7.9 GB" for
`write researcher_summary`; that figure was memory spill plus disk spill and is withdrawn. Measured
separately (from each run's `stage-metrics.tsv`, the only step that spills):

| Run | `write researcher_summary` memory spill | disk spill |
| --- | --- | --- |
| round-4-final (superseded; for `final/round-4` see the runbook, sections 3.3 and 7) | 6,914 MB | 1,017 MB |

### Build and runtime (Round 5b, finding m4; read-only)

The local runs used scala-library 2.13.18 (`versions.scalaLibraryLocal`). The work order gives the
EMR target as 2.13.17 (EMR emr-spark-8.1.0, Spark 4.1.1). That pin is not recorded elsewhere in the
repository and is not verified here (`versions.scalaLibraryEmrTarget`). `project/Packaging.scala:21-38`
(`assemblySettings`) does not override sbt-assembly's default `includeScala = true`, so the
sparkAnalytics fat jar bundles scala-library; `build.sbt:126-134` applies those settings to
sparkAnalytics. Whether the bundled 2.13.18 or the cluster's 2.13.17 wins on EMR depends on the
classpath order and was not tested. This is for build-engineer; nothing in the build was changed.

Orchestrator experiment (Round 5c, cited, not run by spark-engineer): with a session-only
`dependencyOverrides` to scala-library 2.13.17, the sparkAnalytics test classpath held only
`scala-library-2.13.17.jar`, and all 66 tests then present passed with no linkage errors. No file
was changed.

Every run manifest of every round (from the Round 5c regeneration on) records, under `versions`:
- `scalaLibraryRuntime`: `scala.util.Properties.versionNumberString`, the version actually loaded;
- `scalaLibraryLocal`: the version in the loaded jar's file name. It reads `unknown` when
  scala-library is loaded from the fat jar. The jar's file name, `scholarchain-spark-0.1.0.jar`,
  does not match the `scala-library-([0-9][^/]*)\.jar` pattern in `RunVersions.scala:16-19`. The
  jar smoke manifest shows this: `final-jar-smoke/round-4/run-manifest.json` line 54,
  `"scalaLibraryLocal": "unknown"`, next to `scalaLibraryRuntime` 2.13.18. In that case,
  `scalaLibraryRuntime` and `scalaLibraryJar` are the fields to read;
- `scalaLibraryJar`: the jar location;
- `scalaLibraryEmrTarget` and its source;
- `scalaLibraryFatJar`;
- `sparkSqlAnsiEnabled` and `sparkSqlLegacySizeOfNull`.

All of them come from `RunVersions.fields`.

Note on `scalaLibraryEmrTargetSource` (Round 5d, finding m6). Its text, written into every run
manifest (`RunVersions.scala:29`), ends "all 66 tests passed." That describes the orchestrator's
experiment run before Round 5c added `Round5cSuite`, with 66 tests; it did not cover `Round5cSuite`
(5 tests). The string is left unchanged because it is manifest text and changing it would need
regeneration. The orchestrator is rerunning the experiment on the 71-test suite in Round 5d and
reports that result itself; this document does not cite one.

### Known limits (Round 5b, findings m5 and m7 accepted)

- Round 1 inputs (the Phase 5 ER run and the Hadoop J09 export) are identified by run ID, URI and
  byte size in the Round 1 manifest, but not by content checksums.
- Some intermediate tables lack the mode or window columns (for example Round 1 `venue`, `topic`,
  `institution`, `work_member`, `published_in`, `has_topic` and `accepted_link`). The export complies:
  every exported table carries mode, window, `exportRole`, `windowed` and the flag columns
  (`export-required-columns`).
- Caches (finding m10): Round 4 now releases the best-match caches after `group_best_match` is
  written, the job 10 caches before job 11, and `metrics`/`flags` after the export manifest. The
  decoded-input caches of Round 1 (`Decode.scala:52`) are used throughout that run and are released
  only when the session stops; that is left as is and documented here.

Accepted minors (Round 5d, human decision; no code changed):
- m2: the sidecar audit (`provenance-input-record-count`, `ProvenanceCounts.scala:88-93`, run in
  Round 4 at `Round4Exports.scala:2220-2230`) does not record how many sidecars it checked, so it
  would pass with zero sidecars. Accepted because fixing it changes how a manifest is written (it
  would need regeneration), and the per-input audits back it: `provenance-inputs-declared`,
  `provenance-inputs-read` and `provenance-checked-equals-recount`.
- m3: in Rounds 2-4 the written total and the recount total share one summing and filter function
  (`ProvenanceCounts.inputRecordCount`, `ProvenanceCounts.scala:20-26`, called for the recount at
  `:55`). The counts themselves are independent. Only Round 1 cross-checks the summing rule with a
  separate expression (`Round1GraphBuild.scala:645-648`).
- m7: Round 1 writes `provenance.inputRecordCountRecount` as a string (`Round1GraphBuild.scala:1419`,
  a `Long` converted by ujson), Rounds 2-4 write it as a number, and only Round 4 writes
  `provenance.inputRecordCount` to its manifest (`Round4Exports.scala:370`). Accepted because fixing
  it changes how a manifest is written.

## Summary wording (Round 5a)

A count in a summary text is followed by the singular noun phrase when it is exactly 1 and the
plural otherwise (`Summaries.Counted`, `Summaries.counted`, phrases registered in
`Summaries.PluralForms`): publications, distinct coauthors, coauthor occurrences, researchers,
coauthor edges, resolved researchers, canonical works (with "carries"/"carry" and "it"/"them"),
hops, supporting works. Facts are unchanged.

Soft invariants:
- works without a year or outside the baseline get no paper summary (counted);
- `export-bucket-configured` fails only while the bucket is the `CHANGE_ME` placeholder. It passes
  since Round 5b, because the runs of record use `--export-bucket scholarchainmpate372-phase6`
  (text only; nothing is uploaded).
