# Phase 6 Round 3: Step 0 flag columns, communities, bridges, paths

Owner: spark-engineer. Code: `modules/spark/src/main/scala/scholarchain/spark/phase6/`
(`CollaborationStats.flagCoreContract`, `Communities`, `Bridges`, `ShortestPaths`, `Round3Config`,
`Round3GraphAnalytics`). Runner usage: `Round3Config.Usage`.

## Step 0: `researcher_metrics` core-contract flags (round-2-flagged)

Human decision on Round 2, option (c): rows that core's `ResearcherMetrics.validateWithCap`
rejects are kept and flagged. Nothing in core and nothing in how T, M or C are computed changed.

New columns on `round-2-flagged/tables/researcher_metrics` (all other columns unchanged):

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| coreContractViolation | boolean | no | true when core rejects the row |
| brokenRules | array<string> | no (empty when the row passes) | sorted, distinct rule names `<field>: <core message>`, for example `distinctCoauthorCount: must be <= totalCoauthorOccurrences` and `maximumCoauthorsOnOnePaper: must be <= distinctCoauthorCount` |

The row is validated as a core `ResearcherMetrics` built from the row (componentId, coreness,
window, `maximumTeamWorksUri`, the run provenance). **Any report or export that drops flagged rows
must say so**; the Round 2-flagged manifest gives every distribution twice, `allRows` and
`excludesFlaggedRows`.

The rerun is a new run (new config hash, new run ID) written to `round-2-flagged/`; the original
`round-2/` is untouched. Its manifest names the Round 1 run and manifest SHA-256 and the original
Round 2 run (`originalRound2`). For every table it checks the same row count and the same content
hash (sum of `xxhash64` over the original columns, `maximumTeamWorksUri` compared from `tables/` on
because it embeds the output location) against the original Round 2 table
(`compareWithOriginalRound2.<table>`, invariants `rerun-equals-original-round2.<table>`).

## Round 3 inputs

- `round-2-flagged`: `researcher_component`, `component` (row counts checked against its
  manifest; run ID, manifest SHA-256 and status checked; it must name the same Round 1 run).
- `round-1`: `coauthor_edge` (the only edges), `coauthor_supporting_work` (path evidence),
  `possible_same` (read only to prove that no path hop is a possible-same-only link).

## Rules applied

- Edges are `coauthor_edge` rows only. `possible_same` is never an edge, hop, community or bridge
  input.
- Every component reference is keyed on (includeProbabilisticMerges, windowStart, windowEnd,
  componentId): mode and window are partition columns of every table and every join is done within
  one mode and window.
- Every table has `algorithm` (string) and `parameters` (string, JSON) columns and the partition
  columns `includeProbabilisticMerges` (boolean), `windowStart` (int), `windowEnd` (int).

## Job 6: communities (`label-propagation`)

Definition: deterministic synchronous weighted label propagation (`Communities`). Each researcher
starts with its own ID. Each iteration it collects a self vote for its current label, of weight
`selfWeight` (1.0) times its largest incident edge weight, and, from each coauthor edge, the
neighbour's label with weight = the edge weight (joint publications in the window). The self
vote is scaled because a fixed self vote of 1 let two nodes joined by a heavier edge swap labels
forever. That happened in Round 3 full run 1: 5,741 nodes oscillated from iteration 17 in
false/1000-2027. A regression test covers the case. It takes the label with the highest total. Ties go to the
smallest label. All nodes update together. The run stops when nothing changes, or at 50 iterations.
Labels move only along edges, so a community is always inside one component; `communityId` is the
winning label (a researcher ID).

Limitations:
- **Non-determinism**: classic label propagation is random in order and ties. Synchronous updates
  and the smallest-label tie-break remove that, so reruns, partitionings and input orders give the
  same result (tested). The cost is a bias towards small IDs when ties occur.
- **Oscillation**: synchronous updates can flip two labels back and forth (bipartite-like parts).
  The self vote damps this. At the cap the last state is kept, and the run is reported as not
  converged (a soft invariant, `communities-converged`).
- **Resolution**: there is no resolution parameter, and nothing global is optimised (this is not
  modularity). Dense groups are found. Loosely joined groups may merge, and long chains may split.
  In rare cases one label can cover two non-adjacent groups of one component.

Tables:
- `community`: communityId string, componentId string, communitySize long, internalEdgeCount long. Key (partitions, communityId).
- `researcher_community`: researcherId string, componentId string, communityId string, communitySize long. Key (partitions, researcherId).
- `cross_community_edge`: edgeId string, lowResearcherId string, highResearcherId string, weight double, componentId string, lowCommunityId string, highCommunityId string. Key (partitions, edgeId).

## Job 7: bridges (`participation-coefficient`)

Exact, with no sampling (`Bridges`). For researcher i with degree k_i and k_is edges into community s:
- participationCoefficient = 1 - sum_s (k_is / k_i)^2 (Guimera and Amaral). It is in [0, 1), and is 0 for an isolated researcher.
- crossCommunityDegree is the number of edges to other communities.
- distinctNeighbourCommunities is the number of communities among i's neighbours.
- distinctOtherCommunities is the number of those communities other than i's own, that is, the communities i connects to directly.

All of these are unweighted. Selection: the top 20 by participation, then cross-community degree, then ID, among researchers with degree >= 5 (`selected`, `bridgeRank`). The degree floor stops degree-1 or degree-2 researchers from ranking on noise. Betweenness was not computed.

Limitation: the measures inherit every limitation of the community method.

Table `researcher_bridge`: researcherId, communityId, degree long, crossCommunityDegree long,
distinctNeighbourCommunities long, distinctOtherCommunities long, participationCoefficient double,
bridgeRank int null, selected boolean, componentId string. Key (partitions, researcherId).

## Job 5: paths (`multi-source-bfs`), window 1000-2027 only

Distributed multi-source BFS over `coauthor_edge` (`ShortestPaths`). All sources expand one hop per
iteration together. A node's parent is the smallest researcher ID among its predecessors at the
previous level, so equal-length alternatives resolve deterministically. Paths are rebuilt by
iterative parent joins. No all-pairs computation runs, and the graph is never collected on the driver.

Benchmark selection (seed 20261114, recorded in the manifest):
- hash = `xxhash64(seed, researcherId)`.
- Sample: the 10 smallest-hash members of the largest component.
- Benchmark sources: the first 2 of the sample. Their targets are, for each distance in {1, 2, 3, 4, 5, 6, eccentricity}, the smallest-hash node at that distance.
- Small components: 3 components of size 3 to 20 with the smallest `xxhash64(seed, componentId)`. For each, the source is the smallest-hash member and the target is the farthest member.
- Crossing pairs: (benchmark source 1, small source 1), (small source 1, small source 2), (benchmark source 2, the smallest-hash singleton). Their status is "no path", established from component membership. No search is run for them.

Path evidence: one row per hop, with the coauthor `edgeId` and every supporting work of that edge in the window.

Sampled path length in the largest component: exact BFS distances from the 10 sampled sources to every reachable node. The average path length is the mean distance. The standard error is the sd of the per-source means divided by sqrt(10). The effective diameter is the interpolated 90th percentile.

Limitations of the sampled path length:
- Sources are uniform over researchers.
- With 10 sources the standard error reflects source variation only.
- The maximum observed distance is a lower bound on the diameter.

Tables:
- `benchmark_pair`: pairId string, kind string, source string, target string, sourceComponentId, targetComponentId, status string, length int null, nodes array<string> null, selectionSeed long.
- `path_hop`: pairId, hopIndex int, fromResearcherId, toResearcherId, edgeId, supportingWorkIds array<string>, supportingWorkCount long.
- `path_length_sample`: source string, dist int, reachable long, componentId string.

## Iteration and checkpointing

Statistics truncation (`GraphIteration.truncate`): after each checkpoint the state is rebuilt
from its RDD and schema. A checkpoint keeps the origin plan's size statistics, and Spark's size-only
estimate of a join is the product of its children's sizes, so the estimate compounded each
iteration until `BigInteger` overflowed. Round 3 full run 1 failed this way at label-propagation
iteration 26. Rebuilding drops only the inherited statistics; the data and the lineage cut are
unchanged. This applies to components, coreness, label propagation and BFS. Round 2-flagged ran
before this change and stayed below the threshold (at most 32 iterations).

Label propagation and BFS cut the lineage every iteration with a local checkpoint. They also write a reliable checkpoint to `round-3/checkpoints/` every 5 iterations.

Caps:
- label propagation: 50 iterations; not converging is a soft failure.
- BFS: 100 levels; not finishing is a hard failure.

Iterations and per-iteration change counts are recorded in the manifest.
