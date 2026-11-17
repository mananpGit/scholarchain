 # Phase 6 Round 2: report

  STATUS: COMPLETE for Round 2 scope (jobs 3, 4, 8 in both modes and all 4 windows). One open
  decision: 8 core-contract invariants FAIL under human decision 4 (see RISKS 1). Rounds 3-5 not                                                                             
  started.

  OWNER: spark-engineer (implementation). Orchestrator (main session): routing and read-only checks.

  WORK ORDER: Phase 6 Round 2.
  - Job 3: collaboration breadth and team-size statistics.
  - Job 4: connected components.
  - Job 8: k-core.
  - Read Round 1 outputs only (run:b8bfb9b0e712d87e37f34a5ff22e047d).
  - Run includeProbabilisticMerges = false and true, and report the delta.
  - Apply human decisions 1-5 on Round 1:
    1. the "24" means works only; all 33,645 cross-cluster pairs stay possibleSame, never merged,
       never in the coauthor graph;
    2. J09 is correct;
    3. keep the fallback IDs;
    4. team size = work.maxSourceTeamSize, plus work.distinctResearcherCount and a flag where they
       differ;
    5. leave the Topic, Institution and Venue gaps unfilled.

  FILES CREATED (from `git status --short`, run by me [V]):
  - `?? modules/spark/PHASE6-ROUND2-SCHEMAS.md` (new this round)
  - `?? modules/spark/src/main/scala/scholarchain/` (now also contains the Round 2 sources)
  - `?? modules/spark/src/test/scala/scholarchain/` (now also contains the Round 2 tests)
  - carried over from Round 1, still untracked:
    - `?? modules/spark/PHASE6-ROUND1-SCHEMAS.md`
    - `?? modules/spark/src/test/resources/`
    - `?? docs/agent-runs/phase-06/` (not written by the orchestrator or, per its report, by
      spark-engineer)

  Round 2 file names inside those directories are [R]; I did not list them:
  - main: phase6/{CollaborationStats, GraphIteration, ConnectedComponents, KCore, Round2Config,
    Round2GraphAnalytics}.scala
  - test: phase6/{CollaborationStatsSuite, GraphAlgorithmsSuite}.scala

  Git-ignored outputs in modules/spark/target/phase-06/round-2/:
  - run-manifest.json, stage-metrics.tsv, physical-plans.txt
  - commands-and-exit-codes.txt, full-run-1.log
  - checkpoints/, tables/**

  FILES MODIFIED: none tracked. `git status --short` shows no ` M` entries [V]. The Round 1 sources
  are untracked, so git cannot show whether scalafmt touched them in Round 2. The agent says only
  Round 2 files were reformatted (6 main + 2 test) [R; the reformat count is in the command log, V].

  COMMANDS RUN (spark-engineer, from round-2/commands-and-exit-codes.txt, which I read [V]):

  | # | Command | Exit | Seconds | Note |
  |---|---|---|---|---|
  | 1 | read-only shasum and jq on round-1/run-manifest.json | 0 | 0 | |
  | 2 | `cd round-1 && mkdir ../round-2` | 1 | 0 | refused by the fence (`..`); nothing ran |
  | 3 | `sbt -batch 'sparkAnalytics/testOnly ...CollaborationStatsSuite ...GraphAlgorithmsSuite'` | 0 | 15 | 14 passed |
  | 4 | `sbt -batch sparkAnalytics/Test/compile` | 0 | 6 | |
  | 5 | `sbt -batch sparkAnalytics/scalafmt sparkAnalytics/Test/scalafmt` | 0 | 4 | 6 main + 2 test reformatted |
  | 6 | `sbt -batch sparkAnalytics/scalafmtCheckAll sparkAnalytics/test` | 0 | 24 | 31 passed |
  | 7 | `Round2GraphAnalytics` full run | 0 | 524 | status COMPLETE |
  | 8 | `sbt -batch sparkAnalytics/scalafmtCheckAll sparkAnalytics/test` | 0 | 24 | 31 passed, final check |

  Settings on the full run [V from its command line]: master local[8], 64 shuffle partitions,
  -Xmx12g, checkpoint every 5 iterations, max iterations 200, max-team work cap 100.
  `SBT_EXIT=0 SECS=524` and `status=COMPLETE` are confirmed in full-run-1.log [V].

  Orchestrator commands (all read-only): `git status --short`; Read of the command log; ls of
  .git/claude-hooks/; grep and cut on round-2/full-run-1.log and .git/claude-hooks/last-run.log.

  TEST RESULTS:
  - Latest `sbt check`: PASS [V]. This was the Stop hook's run, which finished 2026-11-14 16:37:21
    CST after 996 s. I read last-pass and last-run.log:
    - test totals: 543 + 361 + 153 + 31 + 186 = 1,274 passed, 0 failed, 0 errors;
    - 31 of those are sparkAnalytics;
    - it ran after the last Round 2 command (22:29Z = 16:29 CST), so it covers the Round 2
      sources [V by timestamps].
  - sparkAnalytics: 31 passed, 0 failed; 14 of them are new [V from the command log and the hook
    log].
  - What the fixtures cover [R; I did not read the test code]:
    - Job 3: all seven measures by hand, including a work with team size 3 vs 4 distinct
      researchers, a solo researcher with 0 coauthors, and a case where M > C.
    - Job 4: disjoint pairs, a singleton, a 5-chain; determinism under reversed or shuffled input
      and repartitioning; an unconverged run is flagged.
    - Job 8: triangle with a tail (2,2,2,1); K4 (3); star (1); path plus an isolated node (1s and 0);
      K4 plus a node tied to two members, where a naive degree threshold gives the wrong answer.

  VALIDATION RESULTS:
  - Invariants: 85 PASS, 8 FAIL [V by grep counts on full-run-1.log].
  - All 8 FAILs are `core-researcher-metrics-contract` [V]:

  | Window | Violations, false | Violations, true |
  |---|---|---|
  | 1000-2027 | 1,658 | 1,058 |
  | 2011-2015 | 369 | 194 |
  | 2016-2020 | 587 | 268 |
  | 2021-2025 | 806 | 458 |
  | total | 3,420 | 1,978 |

    - Totals are [V by arithmetic]: about 0.41% of 838,398 rows and 0.25% of 795,961 rows [I].
    - Breakdown by rule [R]: in false/1000-2027, 1,566 rows break C <= T and 92 break M <= C.
    - The agent labels these "soft" and expected. The run still wrote status=COMPLETE.
  - Input checks [R]:
    - the Round 1 manifest sha256 (edf78a82…), run ID and status COMPLETE match;
    - the schemas and row counts of authored, work, researcher and coauthor_edge match Round 1;
    - 0 AUTHORED works lack maxSourceTeamSize.
    The sha256 and run ID passed to the job are [V from its command line].
  - Works where maxSourceTeamSize differs from distinctResearcherCount: 3,257 (false) and 1,008
    (true) [V from the log]. Round 1 reported 3,251 and 1,001 for "researchers exceed largest
    source team", a slightly different measure [I].
  - Per-table row counts [V from the `count table.*` lines; true = cumulative minus false, and every
    subtraction gives the agent's figure]:

  | Table | false | true | Parquet files (false / cumulative) |
  |---|---|---|---|
  | researcher_metrics | 838,398 | 795,961 | 256 / 512 |
  | researcher_component | 838,398 | 795,961 | 256 / 512 |
  | researcher_coreness | 838,398 | 795,961 | 35 / 69 |
  | researcher_max_team_work | 918,453 | 878,610 | 73 / 146 |
  | component | 94,942 | 87,298 | 256 / 512 |
  | work_team_size | 481,213 | 481,213 | 32 / 64 |

    - The 838,398 metrics rows equal the sum of the false window node counts:
      445,088 + 112,624 + 137,200 + 143,486 [V by arithmetic].
    - work_team_size is larger than the 296,425 works. It is probably one row per work per window it
      falls in [I; not verified].
  - Job 4, components [V from the components summary lines]:

  | Window | Mode | Components | Largest | Fraction | Singletons | Iterations |
  |---|---|---|---|---|---|---|
  | 1000-2027 | F | 42,247 | 327,529 | 0.7359 | 14,684 | 19 |
  | 1000-2027 | T | 38,705 | 316,734 | 0.7551 | 14,578 | 18 |
  | 2011-2015 | F | 18,194 | 46,491 | 0.4128 | 4,606 | 32 |
  | 2011-2015 | T | 17,242 | 48,435 | 0.4448 | 4,576 | 32 |
  | 2016-2020 | F | 18,569 | 61,734 | 0.4500 | 3,507 | 23 |
  | 2016-2020 | T | 16,965 | 65,147 | 0.4981 | 3,469 | 23 |
  | 2021-2025 | F | 15,932 | 68,678 | 0.4786 | 1,943 | 26 |
  | 2021-2025 | T | 14,386 | 72,149 | 0.5274 | 1,929 | 25 |

    - Every run converged. components-converged PASS [V for false/1000-2027, where the last iteration
      changed 0 labels; R for the others].
    - Component ID = the smallest researcher ID in the component [R].
    - Nodes and edges per window [R], except false/1000-2027: 445,088 nodes and 1,296,642 edges
      match Round 1 [V].
  - Job 8, coreness:

  | Window | Max core (false / true) | Iterations (false / true) | Median core | Tag |
  |---|---|---|---|---|
  | 1000-2027 | 61 / 61 | 21 / 23 | 3 | false [V]; true and median [R] |
  | 2011-2015 | 44 / 44 | 14 / 14 | 3 | [R] |
  | 2016-2020 | 43 / 43 | 10 / 14 | 3 | [R] |
  | 2021-2025 | 61 / 61 | 11 / 11 | 4 | [R] |

    - false/1000-2027 converged, with coreness-converged PASS [V].
    - Core distribution for false/1000-2027, core:count [V for the start of the log line]:
      0:14,684, 1:50,503, 2:81,099, 3:83,860. The rest is [R]: 4:68,766, 5:50,887, 6:30,792,
      7:19,615, 8:12,263, 9:7,900, 10:5,314, with a tail up to 61 (62 researchers, one 62-author
      clique).
    - Coreness is unweighted [R].
  - Job 3 distributions, min/median/p95/max [R; spot check: the P max of 238/249 matches the Round 1
    longest work lists, V]. The all-years window:

  | Measure | false | true |
  |---|---|---|
  | P | 1/1/6/238 | 1/1/7/249 |
  | C | 0/4/18/398 | 0/4/18/369 |
  | T | 0/4/23/1211 | 0/4/25/1211 |
  | A | 0/3/8/61 | 0/3/8/61 |
  | M | 0/3/10/61 | 0/3/10/61 |
  | W | 0/4/23/1216 | 0/4/25/1213 |

    - The other windows are in the agent's report and the manifest [R].
    - The largest maximumTeamWorkCount is 22, under the cap of 100, so 0 lists were truncated [R].
  - False-vs-true delta, highlights (true minus false). Researchers -25,642 [V by arithmetic].

  | Window | Components | Largest component | Fraction | Singletons |
  |---|---|---|---|---|
  | 1000-2027 | -3,542 | -10,795 | +0.019 | -106 |
  | 2011-2015 | -952 | +1,944 | +0.032 | -30 |
  | 2016-2020 | -1,604 | +3,413 | +0.048 | -38 |
  | 2021-2025 | -1,546 | +3,471 | +0.049 | -14 |

    All of these are [V by arithmetic on the summary lines above]. Medians of the Job 3 measures are
    unchanged and p95 moves by at most +2 [R]. The full delta is in the manifest under
    deltaTrueMinusFalse [R].
  - Partitioning and shuffle per step [R; I did not aggregate stage-metrics.tsv, because the fence
    blocks awk for the orchestrator]:

  | Step | Stages (F / T) | Tasks (F / T) | Shuffle MB (F / T) | Time s (F / T) |
  |---|---|---|---|---|
  | components | 808 / 789 | 11,487 / 11,110 | 11,909 / 10,856 | 120 / 111 |
  | coreness | 489 / 536 | 5,185 / 5,433 | 8,378 / 8,861 | 83 / 101 |
  | Job 3 | 90 / 90 | 2,988 / 2,958 | 614 / 601 | 48 / 45 |

    - Run total: 43.8 GB shuffle read and 43.8 GB write; spill 0.
    - Longest stage: 4.3 s.
    - Joins are sort-merge on researcherId.
    - Checkpointing: a local checkpoint every iteration and a reliable checkpoint every 5.

  ASSUMPTIONS:
  - Windows are those of Round 1: 1000-2027, 2011-2015, 2016-2020, 2021-2025 [R; they match the
    Round 1 command line, V].
  - The graph nodes for a window are researchers with at least one work in that window [R].
  - T_r and M_r take team size from work.maxSourceTeamSize (decision 4). C_r and W_r come from
    coauthor edges [R].
  - M-work cap = 100, core's default and maximum [R; V that it was passed on the command line].
  - Coreness is unweighted [R].
  - Component iteration count equals diameter + 1 (label propagation). No large-star/small-star
    algorithm was used [R].

  RISKS (open findings):
  1. Core contract versus decision 4.
     - Core's ResearcherMetrics.validateWithCap rejects 3,420 (false) and 1,978 (true)
       researcher-window rows [V].
     - The cause: T and M count team members per source record (maxSourceTeamSize), while C counts
       distinct canonical coauthors from edges, so C <= T and M <= C can break [R; plausible, I].
     - The rows were written anyway and the run is marked COMPLETE.
     - Round 3 and the export would carry rows that core calls invalid. Needs a decision.
  2. Component-ID rule (smallest researcher ID) is deterministic, but an ID changes if that member
     leaves the component in a later rerun [I]. Round 3 should key on (mode, window, componentId)
     [I].
  3. Still open from Round 1:
     - Scala 2.13.18 local vs 2.13.17 on EMR;
     - the EMR Hadoop version is unverified;
     - emr-spark-8.1.0 availability in us-east-2 is unverified.
  4. The untracked `docs/agent-runs/phase-06/` (unowned path) is still present [V].
  5. gitDirty = true. The manifests record commit 4c5123cd, which does not contain the Round 1 or
     Round 2 code [R; consistent with the untracked sources, V].
  6. Weighted coreness was not computed [R].

  MANUAL ACTION REQUIRED:
  - Decide RISKS 1. Either:
    (a) relax or redefine core's ResearcherMetrics cross-measure rules (domain-engineer), or
    (b) change the team-size rule for T and M (spark-engineer), or
    (c) accept these as flagged rows (spark-engineer adds an explicit flag column).
  - Review the Round 2 numbers before Round 3.
  - Commit if you accept the work (human-only). Decide what to do with
    `docs/agent-runs/phase-06/`.

  BLOCKED-ON OWNER:
  - domain-engineer, only if you choose option (a). No owner is blocked otherwise.
  - The Round 1 fallback-ID item is closed by decision 3.

  BLOCKED-ON EVIDENCE:
  - The `core-researcher-metrics-contract` FAIL lines in
    modules/spark/target/phase-06/round-2/full-run-1.log [V].
  - The invariants in round-2/run-manifest.json, sha256 021b2155…d7fc30 [R; I did not hash it].

  NEXT GATE: Human decision on RISKS 1 and review of the Round 2 numbers. Then Round 3 (jobs 6, 7,
  5), which reads researcher_component.componentId.

  NOT DONE:
  - Rounds 3-5.
  - EMR runs and AWS calls.
  - git add, commit or push.
  - Weighted coreness.
  - Any write to docs/agent-runs/.
  - spark-engineer did not run the full `sbt check`; the Stop hook did.

  NOT VERIFIED BY ME:
  - Per-step shuffle, stage and task counts.
  - Job 3 distributions other than the P max.
  - Coreness figures beyond false/1000-2027.
  - Window node and edge counts beyond false/1000-2027.
  - The breakdown of contract failures by rule.
  - The Round 2 file names.
  - The manifest sha256.
  - What work_team_size counts per row.
  - The test code. I read no Scala source.