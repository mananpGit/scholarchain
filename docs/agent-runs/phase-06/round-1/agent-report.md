# Phase 6 Round 1: report

  STATUS: COMPLETE for Round 1 scope (spike, Job 1, Job 2, fixture tests, full local run in both
  modes). Human review of counts and invariants is still pending before Round 2.
  
  OWNER: spark-engineer (implementation). Orchestrator (main session): routing and read-only checks.

  WORK ORDER: Phase 6 Round 1 of 5, run in this order:
  1. Step 0 spike (TSV -> groupBy -> Parquet -> read back -> equality).
  2. Job 1, canonical researcher and authorship builder, with refined clustering and
     includeProbabilisticMerges = false / true.
  3. Job 2, temporal weighted coauthorship graph with year windows.
  4. Fixture tests, then a full local run on Phase 5 run=2d15ada20e845d426f38ea57231e7ad0.
  5. Follow-ups the orchestrator routed:
     - scalafmt on 14 unformatted files;
     - a fix for the empty-table read-back crash, with a fixture test;
     - a rerun.

  FILES CREATED (from `git status --short`, run by me):
  - `?? modules/spark/PHASE6-ROUND1-SCHEMAS.md`
  - `?? modules/spark/src/main/scala/scholarchain/`
  - `?? modules/spark/src/test/resources/`
  - `?? modules/spark/src/test/scala/scholarchain/`
  - `?? docs/agent-runs/phase-06/` (NOT written by spark-engineer or by me; see RISKS)

  Files inside those directories (listed with `find` [V]):
  - main, 11 files: phase6/{CoreIds, TableIO, RefinedClustering, Decode, Inputs, CoauthorGraph,
    RunMetrics, CanonicalGraph, Round1Config, DecisionRules, Round1GraphBuild}.scala
  - test, 9 files: LocalSpark, SparkSpikeSuite, tools/InputInspect,
    phase6/{DecisionRulesSuite, RefinedClusteringSuite, CoauthorGraphSuite, TableIOSuite, Fixtures},
    and resources/log4j2.properties
  - also two `.gitkeep` files, under src/main/scala and src/test/scala
  - git-ignored outputs (not in git status) under modules/spark/target/phase-06/round-1/:
    run-manifest.json, stage-metrics.tsv, physical-plans.txt, commands-and-exit-codes.txt,
    full-run-1.log, full-run-2.log, tables/**

  FILES MODIFIED: none. `git status --short` shows no ` M` entries [V].

  COMMANDS RUN (spark-engineer). Source: commands-and-exit-codes.txt; I read the file [V] for the
  exit codes and durations it records. The commands themselves were run by the agent [R].

  | # | Command | Exit | Seconds | Note |
  |---|---|---|---|---|
  | 1 | `sbt -batch "sparkAnalytics/testOnly scholarchain.spark.SparkSpikeSuite"` | 0 | 8 | spike, 1 passed |
  | 2 | `sparkAnalytics/Test/runMain ...InputInspect` (×2) | 0 / 0 | 52 / 54 | read-only input inspection |
  | 3 | `sbt -batch sparkAnalytics/Test/compile` | 0 | 7 | |
  | 4 | `sbt -batch sparkAnalytics/test` | 0 | 15 | 15 passed |
  | 5 | Full run 1 (`Round1GraphBuild`, both modes) | 1 | 374 | crashed: UNABLE_TO_INFER_SCHEMA on empty `authored_quarantine` |
  | 6 | `sbt -batch sparkAnalytics/scalafmt sparkAnalytics/Test/scalafmt` | 0 | 4 | 9 main + 5 test files reformatted |
  | 7 | `testOnly ...TableIOSuite` against the pre-fix read | 1 | 12 | expected failure, 2 failed |
  | 8 | scalafmt again after the fix | 0 | 4 | 1 file reformatted |
  | 9 | `sbt -batch sparkAnalytics/scalafmtCheckAll sparkAnalytics/test` | 0 | 16 | 17 passed |
  | 10 | Full run 2 (`Round1GraphBuild`, both modes) | 0 | 683 | status COMPLETE |

  The log line `SBT_EXIT=0 SECS=683` and the `manifest written ... status=COMPLETE` line in
  full-run-2.log confirm full run 2 [V].

  Five shell attempts were refused by the fence or the secret guard; nothing ran for them [R]:
  - a for-loop with gzip
  - python3
  - awk
  - a glob-path cd (secret guard)
  - one more refusal logged as "$(...)/$'...'"

  Orchestrator commands (all read-only):
  - tail, grep and sed on full-run-1.log and full-run-2.log
  - ls on the output folder and on .git/claude-hooks/
  - Read of commands-and-exit-codes.txt
  - grep on .git/claude-hooks/last-run.log
  - `git status --short`
  - find on modules/spark
  - `ls -laR` on docs/agent-runs/phase-06/
  - the fence refused my awk aggregation of stage-metrics.tsv, so I did not aggregate shuffle
    metrics per step myself

  TEST RESULTS:
  - Latest `sbt check`: PASS [V]. This was the Stop hook's run, which finished 2026-11-14 15:00:51
    CST after 723 s. I read `.git/claude-hooks/last-pass` and `last-run.log`:
    - `checkModuleBoundaries`, the version-ledger checks and scalafmt all ended `[success]`;
    - test totals: 543 + 153 + 361 + 17 + 186 = 1,260 passed, 0 failed, 0 errors;
    - 17 of those are sparkAnalytics.
  - That run predates the creation of `docs/agent-runs/phase-06/` (15:31-15:33). Those files are 0
    bytes and are not Scala or sbt sources [V by `ls -laR`], but `sbt check` has not run on the
    exact current tree.
  - sparkAnalytics tests: 17 passed, 0 failed [R]; the hook's run also shows the 17 [V]. By suite:
    Spike 1, TableIO 2, DecisionRules 3, RefinedClustering 5, CoauthorGraph 6 [R].
  - TableIOSuite failed against the old read and passes after the fix [R]. The exit-1 run is in the
    command log [V].

  VALIDATION RESULTS:
  - Invariants in full run 2: 58 PASS, 0 FAIL [V by grep counts on full-run-2.log]. The split of 29
    mode-independent, 14 for `false` and 15 for `true` is [R].
  - Spark settings: local[8], spark.sql.shuffle.partitions = 64, -Xmx12g [V from the command line in
    commands-and-exit-codes.txt].
  - Decision counts before dedupe, by (kind, path) [V from the full-run-2.log count lines]:

  | Kind | Path | Count |
  |---|---|---|
  | researcher | deterministic-bibliographic | 2,157,464 |
  | researcher | exact-id | 570,453 |
  | researcher | probabilistic | 69,704 |
  | work | deterministic-bibliographic | 124 [R] |
  | work | exact-id | 24 [R] |
  | total | | 2,797,769 [R] (matches the brief) |

    - Researcher exact-id splits into part-c 453,317 [V] and part-x 117,136 [R]. Adding the work
      exact-id rows gives 117,160 for part-x, which matches the brief [I].
    - Work rows were cut off in my grep, so their counts are [R].
  - After dedupe: researcher exact-id 570,265 [V]. 188 duplicate rows dropped, 0 with conflicting
    paths [V]. Accepted links after dedupe: 2,797,581 [V from the accepted_link table count].
  - Conflict decisions: 3,071 researcher and 46 work [V]. Rejected 6,082,201 and unresolved 523,886
    [R].
  - Clustering summary [V from the cluster.summary lines]:

  | Measure | Refined (false) | Full (true) |
  |---|---|---|
  | Researchers | 445,088 | 419,446 |
  | Singletons | 303,938 | 272,224 |
  | Largest cluster | 241 | 252 |
  | Phase 5 clusters split | 16,319 | 0 |
  | Mentions moved | 31,431 | n/a |
  | Parts from split clusters | 41,961 | n/a |

    The size-bucket distribution, and the claim that full mode reproduces Phase 5 exactly, are [R].
    The phase5-clusters-reproduced invariant is among the 58 PASS [V].
  - Coauthor graph [V from the selfPairsDropped and duplicateSourcePairsAggregated lines]:
    - self-pairs dropped: 6 (false), 8 (true); same-author-key self-pairs: 0 in both;
    - duplicate source pairs aggregated: 4,828 (false), 21,154 (true);
    - source pairs: 1,634,334, the same as the team-implied count and the self-join [V; logged in
      full run 1 with both invariants PASS].

    Coauthor edges per window, false / true:

  | Window | Edges | Max joint publications | Tag |
  |---|---|---|---|
  | 1000-2027 | 1,296,642 / 1,261,127 | 144 / 146 | false [V] (run-1 log), true [R] |
  | 2011-2015 | 246,439 / 241,004 | 38 / 38 | false [V], true [R] |
  | 2016-2020 | 347,828 / 339,054 | 52 / 54 | false [V], true [R] |
  | 2021-2025 | 417,725 / 406,140 | 58 / 59 | false [V], true [R] |

    Check: the four `false` window counts sum to 2,308,634, which equals the coauthor_edge `false`
    row count [V by arithmetic].
  - Per-table row counts [V from the `count table.*` lines in full-run-2.log]. Tables partitioned by
    mode are counted twice: the `true` write re-reads the whole table, so true = second count minus
    first count. Each subtraction gives the figure the agent reported.

  | Table | false | true | Parquet files (false / cumulative) |
  |---|---|---|---|
  | researcher | 445,088 | 419,446 | 64 / 128 |
  | resolves_to | 942,309 | 942,309 | 64 / 128 |
  | work | 296,425 | 296,425 | 64 / 128 |
  | authored | 937,877 | 930,846 | 64 / 128 |
  | authored_quarantine | 0 | 0 | 0 / 0 |
  | affiliated_with | 14,613 | 14,602 | 64 / 128 |
  | affiliated_with_quarantine | 0 | 0 | 0 / 0 |
  | possible_same | 91,137 | 33,621 | 64 / 128 |
  | coauthor_pair_quarantine | 0 | 0 | 0 / 0 |
  | coauthor_pair_work | 1,629,500 | 1,613,172 | 64 / 128 |
  | coauthor_edge | 2,308,634 | 2,247,325 | 256 / 512 |
  | coauthor_supporting_work | 2,836,268 | 2,806,607 | 40 / 80 |

    Tables that don't depend on the mode:

  | Table | Rows | Parquet files |
  |---|---|---|
  | venue | 13,189 | 8 |
  | topic | 1,601 | 8 |
  | institution | 2,764 | 8 |
  | work_member | 296,549 | 64 |
  | accepted_link | 2,797,581 | 123 |
  | published_in | 296,476 | 64 |
  | published_in_quarantine | 0 | 1 |
  | has_topic | 11,952 | 64 |
  | has_topic_quarantine | 0 | 1 |

  - AUTHORED quarantine claim:
    - invariants authored-quarantined, authored-dangling and authored-edge-id-unique: 0 violations
      in both modes [V];
    - quarantineByReason = {} in both modes [V];
    - rows checked: the check covers the mention-to-work rows built from the 942,309 resolves_to
      rows in each mode, aggregated into 937,877 (false) and 930,846 (true) AUTHORED edges. The
      942,309 denominator is [I]; I did not read the code to confirm what the invariant is computed
      over;
    - mention-has-researcher passed in both modes [V];
    - 6 (false) and 7 (true) source records have several slots for one author [V].
  - Partitioning and shuffle:
    - stage-metrics.tsv has 766 lines including the header, so 765 stages. The agent reported "766
      stages" [V by line count; this is a one-line discrepancy].
    - One row I checked [V]: stage 0, "count decoded decisions-accepted", 9 tasks, 49.8 s, input
      377,152,248 bytes and 2,797,769 records, shuffle write 531 bytes.
    - Per-step shuffle totals are all [R]; my aggregation was blocked by the fence:

  | Step | Shuffle write | Detail |
  |---|---|---|
  | coauthor pair mapping | ~1,962 MB per mode | 3 sort-merge joins |
  | refine clusters | ~1,031-1,065 MB | 64-partition cogroup on Phase 5 cluster ID |
  | write coauthor_supporting_work | ~1,015 MB | |
  | mention map and AUTHORED | ~912 MB | |
  | researcher links vs Phase 5 | ~720 MB | |
  | dedupe | ~597 MB | |
  | whole run | 14.9 GB read, 14.5 GB written | spill 0 |

    - Join strategy [R]: sort-merge on the large keys; broadcast hash only for venue, topic,
      institution and conflict pairs.
    - Longest stage: 49.8 s [V for stage 0; that it is the longest is R]. That is well within the
      30-minute limit.

  ASSUMPTIONS:
  - Hadoop input: J09-GraphCandidateExport, run=7604eeb3714c447fa4d9246095cd5804 [R]. Coauthor pairs
    come from J09's pair-candidate (originally J08). J06a and J06b MatchCandidate data were NOT used
    as coauthor edges [R].
  - Year windows: 1000-2027 (the Hadoop bounds), 2011-2015, 2016-2020 and 2021-2025 [V from the
    command line].
  - Edge weight = jointPublicationCount. Policy version = phase6-coauthor-v1. The cap on
    representative works is 5 [R].
  - Canonical Work IDs come from work-clusters. The 24 accepted exact-id work pairs that cross
    clusters are kept as possible_same and not merged [R].
  - SupportingWork.year: windowed edges use only dated works. coauthor_pair_work uses a nullable
    year with no sentinel. 0 undated canonical works, so 0 excluded [V: `work.undated = "0"` in the
    run-1 log]. 595 works have conflicting years [V from the run-1 log]. No core change was needed.
  - Longest per-researcher work list: 238 (false) / 249 (true), for
    res:fa538e035c343c75ca6998db03dd2589 [V from full-run-2.log].

  RISKS (open findings):
  1. "24 cluster-blocked accepts". Accepted pairs whose ends sit in different Phase 5 clusters
     number 33,621 for researchers and 24 for works.
     - The researcher split is 21,367 deterministic-bibliographic, 66 exact-id and 12,188
       probabilistic [V from the run-1 log].
     - The 24 work pairs are [R].
     - The brief's "24" therefore matches works only [I]. All 33,645 are possible_same and none is
       merged. In `true` mode possible_same has 33,621 rows [V by subtraction].
  2. Hadoop folder: the brief says run2 holds J01-J06a; the agent found J01-J09 [R; I did not list
     the folder].
  3. Fallback researcher IDs. anchorKind when false: orcid 102,671; source-author-key 315,494;
     mention-fallback-shared-anchor 26,259; mention-fallback-no-anchor 664 [V]. When true: 102,671;
     302,134; 14,502; 139 [V].
     - Fallback total: 26,923 (false), 14,641 (true) [V by arithmetic].
     - IDs stay unique and pass the core contract [V: invariant PASS], but core has no ruling on
       this rule yet.
  4. Team-size mismatch. work.researchersExceedLargestSourceTeam = 3,251 (false) / 1,001 (true) [V].
     Job 3 team-size metrics need a rule for this. 11,985 works have no author mentions [R].
  5. Thin Topic, Institution and Venue sources (no rows invented):
     - Topic: 1,601 rows [V], all OpenAlex; DBLP and Crossref have 0 [R].
     - Institution: 2,764 rows [V], all ROR; mention links exist only in OpenAlex, 12,508 of 13,855
       mentions, while DBLP has 0 of 928,422 [R].
     - Venue: 13,189 rows [V]: DBLP 11,950, OpenAlex 1,230, Crossref 9 [R].
  6. Scala stdlib 2.13.18 at local runtime vs 2.13.17 on emr-spark-8.1.0 [R; the EMR value was also
     read from AWS docs earlier in this session].
  7. EMR Hadoop version and us-east-2 availability of emr-spark-8.1.0: both UNVERIFIED. The docs
     tool truncates the component table, and no regional statement for 8.1.0 was found.
  8. The supportingWorksUri fragment convention needs a storage-engineer review [R].
  9. `docs/agent-runs/phase-06/` (prompt.md, round-1/agent-report.md, both 0 bytes, created
     15:31-15:33 CST) is untracked under a path with NO owner per docs/agents.md §2.2.
     - Neither the orchestrator nor, per its report, spark-engineer wrote it [V for the
       orchestrator; R for spark-engineer]. It was probably created by the human [I].
     - Nothing was written there for this report.
  10. sparkAnalytics imports two symbols from entityResolution: MatchPath and ClusterStage.Buckets
      [R]. That edge is allowed by CLAUDE.md, and checkModuleBoundaries passed [V from the hook log].
  11. gitDirty = true in the run manifest: the source files are uncommitted, so the run's git commit
      4c5123cd… does not contain the code that produced the outputs [R; matches the untracked files
      in git status, V].

  MANUAL ACTION REQUIRED:
  - Review the Round 1 counts and invariants before Round 2 (start with
    modules/spark/PHASE6-ROUND1-SCHEMAS.md and run-manifest.json).
  - Confirm whether the "24" in the brief meant works only (finding 1).
  - Decide on the empty docs/agent-runs/phase-06/ files (finding 9).
  - Stage and commit if accepted; only the human does this. After commit, the run manifest's git
    commit should be refreshed by a rerun if exact provenance matters.
  - Optionally rerun `sbt check` on the exact current tree.

  BLOCKED-ON OWNER:
  - domain-engineer: the researcher-ID anchor rule for no-anchor and shared-anchor clusters. Does
    not block Round 1.
  - build-engineer / dependency-updater: Scala 2.13.18 vs 2.13.17, and the EMR Hadoop pin, before
    any EMR build.
  - storage-engineer: review of the supportingWorksUri convention.

  BLOCKED-ON EVIDENCE:
  - researcher.anchorKind counts in full-run-2.log (finding 3).
  - The Scala stdlib version recorded in run-manifest.json [R].
  - AWS docs page emr-spark810-release.html, with its component table truncated.

  NEXT GATE: Human review of the Round 1 counts and invariants, then Round 2 (jobs 3, 4, 8).
  Round 2 must resolve the team-size rule (finding 4) before Job 3.

  NOT DONE:
  - Rounds 2-4 (jobs 3-11).
  - CITES edges.
  - Any EMR run or AWS API call.
  - Any pin change.
  - git add, commit or push.
  - Any write to docs/agent-runs/.

  NOT VERIFIED BY ME:
  - Per-step shuffle totals and join strategy (fence blocked aggregation).
  - Size-bucket distribution.
  - Work decision counts.
  - Rejected and unresolved counts.
  - The J01-J09 folder inventory.
  - Topic, Institution and Venue per-source breakdowns.
  - The denominator of the AUTHORED quarantine check.
  - The test-suite breakdown by suite.
  - Scala stdlib 2.13.18.
  - The code itself (I read no Scala source).
  - `sbt check` on the exact current tree (the last pass predates the docs/agent-runs files).

