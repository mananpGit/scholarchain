# Phase 6 Round 2: table schemas and decisions (jobs 3, 4, 8)

Owner: spark-engineer. Code: `modules/spark/src/main/scala/scholarchain/spark/phase6/`
(`CollaborationStats`, `ConnectedComponents`, `KCore`, `GraphIteration`, `Round2Config`,
`Round2GraphAnalytics`). Runner usage: `Round2Config.Usage`.

## Inputs

Only Round 1 outputs, identified by the Round 1 run ID and the SHA-256 of
`round-1/run-manifest.json` (both are command-line arguments and are checked before anything is
read; the Round 1 status must be `COMPLETE`). Tables read, each with an explicit schema whose
non-partition columns are checked against the Parquet footers, and whose row count must equal the
Round 1 manifest's count:

| Round 1 table | Columns used |
| --- | --- |
| `authored` | researcherId, workId, year, includeProbabilisticMerges |
| `work` | workId, year, maxSourceTeamSize, distinctResearcherCount, includeProbabilisticMerges |
| `researcher` | researcherId, includeProbabilisticMerges (count only) |
| `coauthor_edge` | lowResearcherId, highResearcherId, jointPublicationCount, weight, edgeId, includeProbabilisticMerges, windowStart, windowEnd |

The windows are the Round 1 windows, read from the Round 1 manifest: 1000-2027, 2011-2015,
2016-2020, 2021-2025. Raw Phase 5 and Hadoop inputs are not read.

## Layout

Every table is Parquet under `round-2/tables/<table>/` partitioned by
`includeProbabilisticMerges` (boolean), `windowStart` (int), `windowEnd` (int), so every row
records its clustering mode and window. Each table has a core `Provenance` sidecar
`_provenance.json`. Run manifest: `round-2/run-manifest.json` (references the Round 1 run ID and
manifest SHA-256); stage metrics: `round-2/stage-metrics.tsv`; plans: `round-2/physical-plans.txt`;
checkpoints: `round-2/checkpoints/`.

## Decisions

1. **Team-size rule (human decision 4).** The team size of a canonical work is
   `work.maxSourceTeamSize`. A researcher's coauthors on that work = `max(maxSourceTeamSize - 1, 0)`
   (`coauthorsOnPaper`). `work.distinctResearcherCount` is carried in `work_team_size` with the flag
   `teamSizeDiffers`, and per researcher as `teamSizeDisagreementWorkCount`; it is not used by any
   measure.
2. **Which source each measure uses.**
   - From AUTHORED + team size: P (`publicationCount`), T (`totalCoauthorOccurrences` = sum of
     `coauthorsOnPaper`), A (`averageCoauthorsPerPaper` = T / P), M (`maximumCoauthorsOnOnePaper`
     = max `coauthorsOnPaper`) and the works reaching M.
   - From `COAUTHORED_WITH` edges of the same window: C (`distinctCoauthorCount` = degree) and W
     (`weightedDegree` = sum of edge weights; weight = joint publications in the window).
   - Consequence: the two sources can disagree. A work whose largest source team is 4 gives each
     author M = 3 even when only one other author resolved to a researcher (C = 1); unmerged
     cross-source mentions can give C > T. Core's `ResearcherMetrics` cross-measure rules
     (`M <= C`, `C <= T`, `T <= P * M`) can therefore fail. Such rows are not altered; they are
     counted per window and mode (`edgeVsTeam`, `coreContract.errorsByRule`) and the core check is a
     reported, non-blocking invariant (`core-researcher-metrics-contract`).
   - Window rule (as Round 1): a work is in `[windowStart, windowEnd]` when its canonical year is
     inside, inclusive. Undated works are in no window (0 in this data).
   - A metrics row exists for every researcher with at least one work in the window.
3. **Maximum-team cap.** `maximumTeamWorkIds` holds at most 100 work IDs, core's default and maximum
   (`ResearcherMetrics.DefaultMaximumTeamWorkCap = MaxMaximumTeamWorkCap = 100`), chosen by core's
   rule (year ascending, then work ID ascending, first 100, stored sorted by work ID).
   `maximumTeamWorkCount` is the uncapped count and `maximumTeamWorksUri` points at the full list in
   `researcher_max_team_work`. Justification from Round 1: the longest per-researcher work list is
   238 (false) / 249 (true) works and the longest supporting list is 144 / 146, so an uncapped inline
   list could reach ~250 IDs; 100 keeps rows bounded at core's ceiling, and the full list is never
   lost. The run reports how many researcher-windows exceed the cap
   (`maximumTeamWorkCount.aboveCap`). Measured in Round 2 run `run:d18921f86ef2347d63917fe86a27668c`:
   the largest `maximumTeamWorkCount` is 22 (all-years window, both modes) and 0 researcher-windows
   exceed 100, so no list is truncated today.
4. **Component algorithm and ID rule.** Minimum-label propagation over the window's coauthor
   graph (nodes = researchers with a work in the window). `componentId` = the smallest researcher ID
   in the component (`String` order = byte order for `res:<hex>`). It depends only on membership, so
   it is identical across reruns, partitionings and input orders (tested), and stays the same in a
   later run while the component keeps its smallest member.
5. **Dense-subgraph measure: k-core number.** Distributed h-index iteration: start at degree;
   each iteration `core = min(core, h-index of neighbours' cores)`; the fixed point is the exact
   coreness. Unweighted, on the window's simple coauthor graph. Isolated researchers have 0. Checked
   at the fixed point: no node has coreness above its degree or fewer than `coreness` neighbours
   with coreness at least as high.
6. **Iteration and checkpointing.** Components and coreness share `GraphIteration`: the state's
   lineage is cut every iteration with a local checkpoint and written to the reliable checkpoint
   directory every 5 iterations (`--checkpoint-every`). Convergence = an iteration with no change;
   the cap is 200 iterations (`--max-iterations`); not converging is a hard failure. Iteration
   counts and per-iteration change counts are in the manifest (`iterations`, `[<mode>/<window>]
   components`, `[<mode>/<window>] coreness`).

## Tables

Types: `string`, `int`, `long`, `double`, `boolean`, `array<...>`. "null" = nullable. All tables
also have the three partition columns.

### `researcher_metrics`
Key: (researcherId, includeProbabilisticMerges, windowStart, windowEnd).

| Column | Type | Notes |
| --- | --- | --- |
| researcherId | string | `res:` |
| publicationCount | long | P |
| distinctCoauthorCount | long | C (edges) |
| totalCoauthorOccurrences | long | T (team size) |
| averageCoauthorsPerPaper | double | A = T / P |
| maximumCoauthorsOnOnePaper | int | M (team size) |
| maximumTeamWorkCount | long | works reaching M; 0 when M = 0 |
| maximumTeamWorkIds | array<string> | capped at 100, sorted by work ID |
| weightedDegree | double | W (edges) |
| teamSizeDisagreementWorkCount | long | works where maxSourceTeamSize != distinctResearcherCount |
| componentId | string | job 4 |
| componentSize | long | job 4 |
| coreness | int | job 8 |
| maximumTeamWorksUri | string null | set when maximumTeamWorkCount > 0: `<tables>/researcher_max_team_work/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#researcherId=<id>` |

### `researcher_max_team_work`
Full uncapped list of the works reaching M. Key: (researcherId, workId, partitions).
researcherId string, workId string, year int, coauthorsOnPaper int.

### `researcher_component`
Key: (researcherId, partitions). researcherId string, componentId string, componentSize long.

### `component`
Key: (componentId, partitions). componentId string, componentSize long, edgeCount long (edges with
both ends in the component).

### `researcher_coreness`
Key: (researcherId, partitions). researcherId string, degree int, coreness int.

### `work_team_size`
Works whose canonical year is in the window. Key: (workId, partitions). workId string, year int,
maxSourceTeamSize int, distinctResearcherCount long, teamSizeDiffers boolean,
coauthorsOnPaper int (= max(maxSourceTeamSize - 1, 0)).
