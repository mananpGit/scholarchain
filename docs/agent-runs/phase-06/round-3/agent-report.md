# Phase 6 Round 3: report

  ## OUTPUTS
  round-2-flagged (Step 0), under modules/spark/target/phase-06/round-2-flagged/:
  - run-manifest.json, sha256 a1994fd0…b70599 [R; this sha was passed to Round 3 and its
    manifest-sha invariant PASSED, V]
  - stage-metrics.tsv, physical-plans.txt, commands-and-exit-codes.txt, full-run-1.log, checkpoints/
  - tables/: researcher_metrics, researcher_max_team_work, researcher_component, component,
    researcher_coreness, work_team_size (each with _provenance.json [R])

  round-3, under modules/spark/target/phase-06/round-3/:
  - run-manifest.json, sha256 2d1b9ba5…26b98d [R; not hashed by me]
  - stage-metrics.tsv, physical-plans.txt, commands-and-exit-codes.txt, checkpoints/
  - full-run-1.log (failed), full-run-2.log (COMPLETE)
  - tables/: community, researcher_community, cross_community_edge, researcher_bridge,
    benchmark_pair, path_hop, path_length_sample

  Schema docs:
  - modules/spark/PHASE6-ROUND3-SCHEMAS.md (new; also documents the Step 0 columns)
  - PHASE6-ROUND1-SCHEMAS.md and PHASE6-ROUND2-SCHEMAS.md, unchanged [R]

  STATUS: COMPLETE for Step 0 and Round 3 (jobs 6, 7, 5, in both modes). Rounds 4 and 5 not started.

  OWNER: spark-engineer (implementation). Orchestrator (main session): routing, read-only checks, and
  one `sbt check` run.

  WORK ORDER: Phase 6 Round 3.
  - Step 0:
    - flag rows that break core's ResearcherMetrics contract (human decision: option (c));
    - rerun Round 2 into round-2-flagged without overwriting round-2;
    - report flagged counts, 5 examples per broken rule, and P/C/T/A/M/W distributions with and
      without the flagged rows.
  - Job 6 (communities), job 7 (bridges), job 5 (paths). possibleSame is never an edge. Components
    are keyed on (mode, window, componentId). Benchmark pairs include pairs that cross components.
    Run both modes and report the delta.

  FILES CREATED (`git status --short`, run by me [V]):
  - `?? modules/spark/PHASE6-ROUND3-SCHEMAS.md` (new this round)
  - `?? modules/spark/src/main/scala/scholarchain/` and `?? modules/spark/src/test/scala/scholarchain/`
    (now also hold the Round 3 sources)
  - Carried over and still untracked: PHASE6-ROUND1-SCHEMAS.md, PHASE6-ROUND2-SCHEMAS.md,
    modules/spark/src/test/resources/, docs/agent-runs/phase-06/
  - Round 3 file names [R]:
    - main, phase6/: Communities, Bridges, ShortestPaths, Round3Config, Round3GraphAnalytics (.scala)
    - test, phase6/: Round3AlgorithmsSuite.scala
  - Git-ignored outputs: see OUTPUTS.

  FILES MODIFIED: git shows no ` M` entries [V], but every module source file is untracked, so git
  cannot show edits to earlier-round files. The agent reports these edits [R]:
  - CollaborationStats.scala: flagCoreContract, brokenRules, ruleName
  - Round2GraphAnalytics.scala: flags, the Step 0 analysis, comparison with the original Round 2
  - Round2Config.scala: the --previous-round2-* options
  - GraphIteration.scala: `truncate`
  - CollaborationStatsSuite.scala: the Step 0 test
  - scalafmt passes

  COMMANDS RUN (spark-engineer). I read both commands-and-exit-codes.txt files [V].

  round-2-flagged log:

  | Command | Exit | Seconds | Note |
  |---|---|---|---|
  | CollaborationStatsSuite | 0 | 11 | 5 passed |
  | CollaborationStatsSuite, flagging disabled | 1 | 12 | expected fail, 1 failed |
  | Test/compile | 1 | 5 | ClassTag error |
  | Test/compile | 0 | 6 | after the fix |
  | Round2GraphAnalytics flagged rerun | 0 | 438 | COMPLETE, run:f530b92e95f617597c0418ab992634b5 |

  round-3 log:

  | Command | Exit | Seconds | Note |
  |---|---|---|---|
  | scalafmt | 0 | 4 | 8 main + 1 test reformatted |
  | scalafmtCheckAll + test | 0 | 26 | 40 passed |
  | Round 3 full run 1 | 1 | 673 | label propagation oscillated, then BigInteger overflow; no manifest |
  | Round3AlgorithmsSuite + GraphAlgorithmsSuite | 0 | 20 | 20 passed |
  | Round3AlgorithmsSuite, truncation disabled | 1 | 1,321 | expected fail, munit timeout |
  | Round3AlgorithmsSuite "*heavy*", old self vote | 1 | 10 | expected fail |
  | scalafmt | 0 | 3 | |
  | scalafmtCheckAll + test | 0 | 25 | 42 passed |
  | Round 3 full run 2 | 0 | 416 | COMPLETE, run:e9816a869515a8656eed8d929c2fcecd |

  Full-run statuses confirmed in the logs [V]:
  - round-2-flagged: SBT_EXIT=0, 438 s
  - round-3 run 2: SBT_EXIT=0, 416 s, "manifest written"

  Orchestrator commands:
  - `git status --short`
  - ls of .git/claude-hooks/ and of the output folders
  - Read of both command logs
  - grep and cut on the run logs
  - `sbt -batch check` (background): exit 0

  TEST RESULTS:
  - `sbt check`, run by me after all of the agent's changes: exit 0 [V].
    - Finished 2026-11-14 18:15:48 CST after 783 s.
    - checkModuleBoundaries: "9 projects, all edges allowed".
    - Tests: 543 + 153 + 361 + 186 + 42 = 1,285 passed, 0 failed, 0 errors.
    - 42 of these are sparkAnalytics.
  - The Stop hook's last recorded result is still the 17:13 formatting failure. That ran before the
    agent's scalafmt pass at 23:15Z (17:15 CST) [V by timestamps], so my run supersedes it.
  - Fixtures [R; I did not read the test code]:
    - Step 0: researchers F and G flagged on M<=C and H on C<=T; 7 rows not flagged. The test fails
      when flagging is disabled [V exit 1 in the log].
    - Job 6: two K4s joined by an edge give 2 communities plus a singleton; smallest-label
      tie-break; deterministic across partitionings; the heavy-edge pair converges.
    - Job 7: barbell, where bridge node x has participation 0.5 and ranks first.
    - Job 5: s-a-t-u path of length 3, with ties resolved to a; deterministic reverse path; a
      cross-component pair gives no path; the possibleSame pair (s, u) is never a hop.
    - Path-length estimator values; regression test for the self-join iteration.

  VALIDATION RESULTS:
  Invariants:
  - round-3 run 2: 64 PASS, 0 FAIL [V by grep counts]. The split of 56 hard and 8 soft
    (label-propagation convergence) is [R].
  - round-2-flagged: 103 PASS and 8 FAIL [V]. The 8 FAILs are the soft core-contract invariants,
    with exactly the Round 2 counts [V]:
    - false: 1,658 / 369 / 587 / 806
    - true: 1,058 / 194 / 268 / 458
  - flagged-rows-kept PASSED in every (mode, window) [V].
  - rerun-equals-original-round2 PASSED for all 6 tables [V]. Row counts match. Content hashes were
    compared over the original columns: I saw the original hash and the label of the rerun field in
    the log, and the agent reports they are equal [R].

  Step 0 (a), flagged rows by rule. The per-rule split is [R]. Each pair adds up to the logged
  total for its scope [V by arithmetic].

  | Window | false C<=T | false M<=C | true C<=T | true M<=C |
  |---|---|---|---|---|
  | 1000-2027 | 1,566 | 92 | 1,019 | 39 |
  | 2011-2015 | 362 | 7 | 188 | 6 |
  | 2016-2020 | 551 | 36 | 260 | 8 |
  | 2021-2025 | 762 | 44 | 441 | 17 |

  Step 0 (b), causes [R; the examples are in the manifest, which I did not read]:
  - C > T: the canonical work has d > s. Its source records together name more distinct researchers
    than the largest single record, because the same people on different sources were not merged.
    The researcher therefore gets edges from several records, but T counts only s - 1.
  - M > C: the researcher is on a smaller source record of a work whose largest record (s authors)
    resolved that slot to a different, unmerged researcher. M = s - 1 counts slots whose pairs never
    reached them. In one case e = 0: a single-author record next to a 14-author record.
  - 5 examples per rule, with researcherId, P, C, T, M, work, s, d and e, are in the agent's report
    [R].

  Step 0 (c), distributions [R]:
  - "All rows" and "excludes flagged rows" give identical min/median/p95/max in every scope except
    true/2016-2020, where P p95 is 4 vs 5 and A p95 is 8.14 vs 8.
  - The values match the Round 2 report.

  Table row counts, round-3 [V from the `count table.*` lines; true = cumulative - false, and every
  subtraction gives the agent's figure]:

  | Table | false | true | Parquet files (false / cumulative) |
  |---|---|---|---|
  | community | 211,074 | 200,645 | 256 / 512 |
  | researcher_community | 838,398 | 795,961 | 256 / 512 |
  | cross_community_edge | 719,719 | 737,066 | 200 / 400 |
  | researcher_bridge | 838,398 | 795,961 | 256 / 512 |
  | benchmark_pair | 20 | 20 | 18 / 36 |
  | path_hop | 80 | 81 | 43 / 87 |
  | path_length_sample | 178 | 176 | 1 / 2 |
  - round-2-flagged row counts equal Round 2 [V].
  - researcher_metrics has a different full-table hash because of the new columns [V, expected].

  Job 6, communities:

  | Window | Communities (F / T) | Cross-community edges (F / T) | Iterations (F / T) |
  |---|---|---|---|
  | 1000-2027 | 111,130 / 104,827 | 468,341 / 479,230 | 18 / 18 |
  | 2011-2015 | 32,034 / 31,103 | 61,815 / 62,753 | 11 / 11 |
  | 2016-2020 | 35,192 / 33,546 | 87,141 / 89,800 | 13 / 16 |
  | 2021-2025 | 32,718 / 31,169 | 102,422 / 105,283 | 13 / 10 |

  - Community and cross-edge counts per window [R]. They sum to the table totals in both modes [V by
    arithmetic].
  - Iterations and size distributions [R]. The largest community, all years, is 298 (false) and 257
    (true) [R].
  - Every run converged, and every community lies inside one component [R; these are among the 64
    PASS, V].
  - Singleton communities, false/1000-2027: 20,881, more than the 14,684 singleton components [R].

  Job 7, bridges. Participation coefficient, exact and unweighted; selection is degree >= 5, top 20
  [R]. All-years window:

  | Mode | min / median / p95 / max | Researchers with P > 0 |
  |---|---|---|
  | false | 0 / 0.32 / 0.76 / 0.981 | 236,137 |
  | true | 0 / 0.32 / 0.778 / 0.981 | 229,908 |

  Top researchers, false/1000-2027 [R]:

  | Researcher | Participation | Degree | Cross-community degree | Other communities |
  |---|---|---|---|---|
  | res:bd69d46a… | 0.981 | 271 | 251 | 116 |
  | res:f9e5fa3f… | 0.980 | 137 | 128 | 75 |
  | res:f224d9e4… | 0.974 | 82 | 81 | 47 |
  | res:c50320b2… | 0.973 | 135 | 125 | 63 |
  | res:d12c6cb9… | 0.973 | 118 | 111 | 61 |

  Job 5, paths (window 1000-2027, seed 20261114). For false, all from the benchmark log line [V]:
  - 20 pairs: L1 and L2 at distances 1-6 and 17, plus S1-S3 inside small components: 17 "path-found",
    each length equal to its target.
  - X1-X3: "no-path: different components (A vs B)", decided from componentId.
  - The path lengths sum to 80, which equals the path_hop rows [V by arithmetic].
  - For true, the agent reports distances up to 18 and the same 17/3 split [R]; I saw only the
    first true rows.
  - Path-hop invariants PASS [R]: every hop is a coauthor_edge, none is possibleSame-only, every hop
    has supporting works.
  - Sampled path length in the largest component, 10 sources [R]:

  | Mode | Pairs | Average (SE) | Effective diameter p90 | Max observed |
  |---|---|---|---|---|
  | false | 3,275,280 | 7.852 (0.232) | 9.41 | 19 |
  | true | 3,167,330 | 7.751 (0.272) | 9.33 | 19 |

  Delta, true minus false:
  - Communities by window: -6,303 / -931 / -1,646 / -1,549 [V by arithmetic on the R per-window
    figures].
  - Cross-community edges by window: +10,889 / +938 / +2,659 / +2,861 [V by arithmetic].
  - Average path length -0.101; effective diameter -0.082 [R].
  - Paths found: no change (17 vs 17) [R].

  Per-step metrics [R; aggregation blocked for me by the fence]:

  | Step | Seconds (F / T) | Shuffle MB (F / T) |
  |---|---|---|
  | Job 6 communities | 98 / 96 | 13,303 / 12,797 |
  | Job 5 BFS | 74 / 72 | ~6,060 / ~5,900 |
  | Job 5 paths | 18 / 18 | 4,275 / 4,344 |
  | Job 7 bridges | 26 / 37 | 1,307 / 1,296 |

  - Round 3 total shuffle: 52.2 GB read and 52.2 GB written; spill 0.
  - Longest stage: 2.97 s in round 3 and 4.25 s in round-2-flagged.
  - Settings [V from the command lines]: local[8], -Xmx12g, 64 shuffle partitions.

  ASSUMPTIONS [R unless tagged]:
  - Paths, benchmarks and the path-length estimate cover window 1000-2027 only. Communities and
    bridges cover all 4 windows.
  - Label propagation: the self vote equals 1.0 × the node's largest incident edge weight; ties go to
    the smallest label; at most 50 iterations.
    the smallest label; at most 50 iterations.
  - Bridges: participation coefficient, unweighted, selection degree >= 5, top 20. No betweenness.
  - BFS: cap of 100 levels, checkpoint every 5, seed 20261114 [V that it appears in the log], 10
    sampled sources. The report also says "13 sources" for BFS. That is probably the 10 samples
    plus the benchmark sources [I].
  - Flagged rows are not excluded from any Round 3 computation; communities, bridges and paths use
    graph edges, not researcher_metrics [I]. The only "excludes flagged rows" output is Step 0 (c),
    and it is labelled as such [R].
  
  RISKS:
  1. Label-propagation change. Full run 1 oscillated: 5,741 labels changed per iteration from
     iteration 17 [V from the command log]. The fix weights the self vote by the node's largest
     incident edge, which departs from textbook LPA. This needs your review; label propagation has
     no general convergence guarantee.
  2. Statistics overflow fix. GraphIteration.truncate rebuilds each checkpointed state from its RDD
     and schema. round-2-flagged ran BEFORE this function was added, so the code in the working tree
     differs from the code that produced round-2-flagged. Outputs are identical by hash [R], but
     rerunning round-2-flagged from the current tree has not been shown.
  3. Singleton communities (20,881) exceed singleton components (14,684), because a degree-1 node can
     keep its own label [R].
  4. Paths cover only the all-years window and the largest component. The SE reflects only the 10
     sampled sources, and the maximum observed distance (19) is only a lower bound on the diameter
     [R].
  5. The participation coefficient is unweighted; no betweenness was computed [R].
  6. gitDirty = true: all Phase 6 sources are uncommitted, so the manifests' commit 4c5123cd does not
     contain the code that ran [V that the sources are untracked].
  7. `docs/agent-runs/phase-06/` (an unowned path) is still untracked [V].
  8. Still open from Round 1:
     - Scala 2.13.18 locally vs 2.13.17 on EMR;
     - the EMR Hadoop version is unverified;
     - emr-spark-8.1.0 availability in us-east-2 is unverified.
  
  MANUAL ACTION REQUIRED:
  - Review RISKS 1 and 2.
  - Decide whether paths and path-length estimates are needed for the per-period windows or beyond
    the largest component before Round 4.
  - Commit if accepted (human only). Decide what to do with docs/agent-runs/phase-06/.
  
  BLOCKED-ON OWNER: none.
  
  BLOCKED-ON EVIDENCE: N/A.
  
  NEXT GATE: Human review of Round 3. Round 4 (jobs 9, 10, 11) then reads round-3 and
  round-2-flagged.
  
  NOT DONE:
  - Rounds 4 and 5.
  - Betweenness centrality.
  - Paths and path-length estimates for other windows and other components.
  - EMR and AWS calls.
  - Git operations.
  - Writes to docs/agent-runs/.
  
  NOT VERIFIED BY ME:
  - The manifest sha256 values and their contents. This includes the Step 0 examples, the cause
    text, and the with/without-flag distributions.
  - Per-rule flag splits.
  - Community, bridge and path-length statistics beyond the totals checked above.
  - The true-mode benchmark rows past the first few.
  - Per-step shuffle metrics.
  - The Round 3 file names.
  - The test code. I read no Scala source.

