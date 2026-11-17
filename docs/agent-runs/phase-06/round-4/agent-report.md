# Phase 6 Round 4: report
  
  ## OUTPUTS
  round-4, under modules/spark/target/phase-06/round-4/:
  - run-manifest.json, sha256 8ea88469…a24032108 [V, shasum]; run:2b6c587ab9776e2d9204fe059e3d7f38,
    status COMPLETE [V, log line "manifest written … status=COMPLETE"]
  - stage-metrics.tsv, physical-plans.txt, commands-and-exit-codes.txt, full-run-1.log, full-run-1.start
  - tables/: window_profile, window_comparison, group_best_match, window_baseline_share,
    researcher_summary, community_summary, paper_summary, topic_summary, path_summary
  - export/
    - export-manifest.json, sha256 36dbe9da…c87aa27 [V, shasum]
    - primary-refined/<table>/includeProbabilisticMerges=false/windowStart=<s>/windowEnd=<e>/
    - secondary-full/<table>/includeProbabilisticMerges=true/…
    - load-manifests/: neptune.json, dynamodb.json, s3Vectors.json, s3.json, each a BLOCKED-ON
      stub [V: listed the directory and read neptune.json; the other three not read]
  - Schema doc: modules/spark/PHASE6-ROUND4-SCHEMAS.md (new). It documents the inclusion rules, the
    label propagation limits, the extra singleton communities, the export layout and the blocked
    loaders [R; I did not read it].
  - Inputs read and unchanged. Manifest sha256 values [V, shasum]:
    - round-1 edf78a82…3a01dc
    - round-2-flagged a1994fd0…b70599
    - round-3 2d1b9ba5…26b98d

  STATUS: COMPLETE for jobs 9, 10 and 11 in both modes. The Neptune, DynamoDB and S3 Vectors loaders,
  and the S3 adapter key layout, are BLOCKED-ON storage-engineer, as instructed. Round 5 not started.

  OWNER: spark-engineer (implementation). Orchestrator (main session): routing, read-only checks, and
  one `sbt check` run.

  WORK ORDER: Phase 6 Round 4:
  - Job 9: compare windows by member overlap; 1000-2027 is a baseline only.
  - Job 10: summaries traced to table columns.
  - Job 11: partitioned Parquet export, with load manifests for Neptune, DynamoDB, S3 Vectors and S3.
  - Both modes, with the delta.
  - Mid-round fix that I routed: the `checkVersionLedger` failure in Round4Suite.

  FILES CREATED (`git status --short`, run by me [V]):
  - New entry: `?? modules/spark/PHASE6-ROUND4-SCHEMAS.md`
  - The Round 4 sources sit inside the already-untracked `modules/spark/src/{main,test}/scala/scholarchain/`.
    File names [R]:
    - main, phase6/: Round4Config, Round4Exports, WindowComparison, Summaries, SummaryTables,
      ExportLayout (.scala)
    - test, phase6/: Round4Suite.scala
    - test, tools/: SchemaInspect, Round4Probe, StageSummary (read-only inspection tools)
  - Carried over and still untracked: PHASE6-ROUND1/2/3-SCHEMAS.md, modules/spark/src/test/resources/,
    docs/agent-runs/phase-06/
  - Git-ignored outputs: see OUTPUTS.

  FILES MODIFIED: git shows no ` M` entries [V], but all Phase 6 sources are untracked, so git cannot
  show edits to earlier-round files. The agent reports that it changed no file from Rounds 1-3 [R].

  COMMANDS RUN (spark-engineer). I read round-4/commands-and-exit-codes.txt [V]:
  | Command | Exit | Seconds | Note |
  |---|---|---|---|
  | shasum of the 3 input manifests | 0 | <1 | all match |
  | SchemaInspect (read-only) | 0 | 10 | |
  | Round4Probe (read-only) | 0 | 13 | topics on 3,984 of 296,425 works; institutions on 12,187 of 445,088 researchers [R] |
  | Test/compile | 1 | 7 | typedLit TypeTag error, then fixed |
  | Test/compile | 0 | 7 | |
  | Round4Suite | 1 | 13 | 1 failed; wrong text in an assertion, behaviour unchanged |
  | Round4Suite | 0 | 13 | 12 passed |
  | job 9 tests, expected fail | 1 | 10 | grouping by ID equality: 3 of 4 tests fail |
  | job 10 tests | 1 | 5 | compile error after the restore, then fixed |
  | job 10 tests, expected fail | 1 | 9 | singleton filter removed |
  | job 11 tests, expected fail | 1 | 10 | forPair ignores the high end's flag |
  | scalafmt; scalafmtCheckAll + test | 0 / 0 | 4 / 29 | 54 passed |
  | Round4Exports full run (local[8], -Xmx12g, 64 partitions, both modes) | 0 | 575 | COMPLETE |
  | ledger fix: scalafmt; check + test; checkVersionLedger | 0 / 0 / 0 | 4 / 34 / 3 | |
  | StageSummary (read-only) | 0 | 8 | |
  | final: scalafmt; check + test; checkVersionLedger | 0 / 0 / 0 | 4 / 32 / 4 | 54 passed; ledger PASS, 197 files |

  - Ledger fix: the expected `s3a://…#edgeId=edge:1` strings in the test are now built by string
    interpolation from parts. The asserted strings are byte-identical, so the test is not weakened [R].
  - Orchestrator commands:
    - `git status --short`
    - shasum of the 5 manifests
    - Read of the commands log
    - grep and cut on full-run-1.log
    - ls of export/, load-manifests/ and modules/storage/src
    - head of neptune.json
    - `sbt -batch check`

  TEST RESULTS:
  - `sbt check`, run by me on the final tree: exit 0 [V].
    - Finished 2026-11-14 21:05:36 CST after 719 s.
    - checkModuleBoundaries: "9 projects, all edges allowed".
    - checkVersionLedger: "197 build/source files free of version literals".
    - Tests: 543 + 153 + 361 + 186 + 54 = 1,297 passed, 0 failed, 0 errors. 54 of them are
      sparkAnalytics, 12 of those new in Round4Suite [R].
  - This run supersedes the hook's 20:23 checkVersionLedger failure.
  - New tests [R; I read no test code]:
    - Job 9: groups matched by overlap, not by ID; the retained-only rule; ARI on split groups; the
      baseline refused as a peer window; config parsing.
    - Job 10: summary numbers traced to source columns; untraced numbers detected; singleton
      communities excluded and the approximate label shown; no-path summaries and hop edges.
    - Job 11: pair flags; the possibleSame guard; the URI scheme; group flags.
  - Each job has a logged expected-fail run [V, exit 1 in the log].

  VALIDATION RESULTS:
  Invariants:
  - 391 PASS and 1 FAIL in full-run-1.log [V, grep -c]. The agent's split is hard 390 PASS / 0 FAIL
    and soft 1 PASS / 1 FAIL [R].
  - The only FAIL is `export-bucket-configured` (soft), with 1 violation, because the bucket is the
    CHANGE_ME placeholder [V]. This is expected.
  - These passed with 0 violations [V, grep]:
    - baseline-not-a-peer-window, peer-comparison-excludes-baseline,
      peer-comparison-windows-are-comparable
    - summary-number-has-source, for all 5 summary tables
    - no-possible-same-table-exported
    - no-possible-same-edge, for coauthor_edge, path_hop and cross_community_edge in both roles
    - export-flagged-rows-kept, for both roles
  - Not grepped by me [R]: dangling references (17 checks per role), unique keys, and exported rows
    equal to input rows.

  Round 4 tables [V from the `count table.*` lines]:
  | Table | Rows | Files | Breakdown |
  |---|---|---|---|
  | window_profile | 8 | 8 | |
  | window_comparison | 30 | 10 | 15 per mode [V, from the export lines] |
  | group_best_match | 235,596 | 54 | |
  | window_baseline_share | 6 | 6 | |
  | researcher_summary | 1,634,359 | 72 | 838,398 + 795,961 [V by arithmetic, R split] |
  | community_summary | 345,300 | 72 | 177,730 + 167,570 [V by arithmetic, R split] |
  | paper_summary | 592,850 | 18 | 296,425 × 2 |
  | topic_summary | 3,202 | 2 | 1,601 × 2 |
  | path_summary | 40 | 15 | 20 per mode |

  Job 9: window comparison.
  - Peer windows: only 2011-15, 2016-20 and 2021-25, compared in all 3 pairs. 1000-2027 appears only
    as a profile baseline and as a containment share [R; invariants V].
  - Inclusion rules [R]:
    - Researchers: a researcher_metrics row exists in the window. Flagged rows are included.
    - Coauthor pairs: compared as (low, high) researcher pairs, because edge IDs hash the window. The
      "retained" variant keeps only pairs whose two ends are in both windows.
    - Components and communities: only researchers present in both windows. Comparison is by member
      overlap (pairs kept together, ARI, best match by Jaccard), never by ID.
  - Why not by ID: IDs only mean something within one window. A component ID is the smallest member;
    a community ID is the winning label-propagation label. Evidence, false mode, 2011-15 vs 2016-20
    [R]: 4,873 community IDs reappear in the next window and 3,229 of them name a different member
    set; for components the figures are 1,172 and 411.
  - Profile, refined mode (false) [R]:
  | Window | Researchers | Edges | Components | Largest component | Approx. communities | Singleton communities |
  |---|---|---|---|---|---|---|
  | 2011-15 | 112,624 | 246,439 | 18,194 | 46,491 | 32,034 | 5,522 |
  | 2016-20 | 137,200 | 347,828 | 18,569 | 61,734 | 35,192 | 4,354 |
  | 2021-25 | 143,486 | 417,725 | 15,932 | 68,678 | 32,718 | 2,587 |
  | 1000-2027 (baseline only) | 445,088 | — | — | — | 111,130 | 20,881 |
    The community counts match Round 3 [V, against the Round 3 report]. The researcher count for
    1000-2027 equals the exported researcher rows, 445,088 [V].
  - Overlap, refined mode (false) [R]:
  | Pair | Researcher Jaccard (in both) | Retained-pair Jaccard | Component share kept / ARI | Community share kept / ARI |
  |---|---|---|---|---|
  | 2011-15 vs 2016-20 | 0.129 (28,593) | 0.271 | 0.500 / 0.261 | 0.297 / 0.305 |
  | 2016-20 vs 2021-25 | 0.119 (29,840) | 0.273 | 0.503 / 0.269 | 0.284 / 0.301 |
  | 2011-15 vs 2021-25 | 0.076 (18,032) | 0.144 | 0.438 / 0.193 | 0.166 / 0.186 |
    Weighted best-match Jaccard: 0.45-0.56 [R].
  - Baseline containment: every window's researchers and pairs lie inside 1000-2027 [R].

  Job 10: summaries (refined / full).
  - Researcher summaries: 838,398 / 795,961.
    - Institutions "not available": 813,589 / 768,458 [R].
    - Topics "not available": 800,364 / 770,028 [R].
    - Flagged rows: 3,420 / 1,978 [R]. These equal the Round 2 flag totals (1,658 + 369 + 587 + 806;
      1,058 + 194 + 268 + 458) [V by arithmetic].
  - Community summaries, size of at least 2 only: 177,730 / 167,570. Singletons excluded: 33,344 /
    33,075 [R]. The refined figure equals the sum of the singleton communities in the profile
    (20,881 + 5,522 + 4,354 + 2,587) [V by arithmetic].
    - Every community summary says "Approximate community (label propagation; membership and the
      number of communities depend on the algorithm and are not exact)" [V, example in the log].
  - Paper summaries: 296,425 per mode. Topics "not available": 292,441 [R].
  - Topic summaries: 1,601 per mode. The text says topic coverage is partial [V, example].
  - Path summaries: 20 per mode, 3 of them "no path" [R]. Example X3 [V, log]: "no path, because
    the two researchers are in different connected components (res:00000eeb… vs res:bd137d77…) …
    no path search was run for this pair."
  - Each summary row carries `sourceColumns` naming table.column, for example
    round-2-flagged.researcher_metrics.distinctCoauthorCount [V, examples in the log].
  - Wording nit [V]: "1 publications".

  Job 11: export.
  - Roles: primary-refined (false) and secondary-full (true). 32 tables per role [R].
  - Rows [V from the `count export.*` lines]:
  | Table | Primary | Secondary |
  |---|---|---|
  | researcher | 445,088 | 419,446 |
  | work | 296,425 | 296,425 |
  | venue | 13,189 | 13,189 |
  | topic | 1,601 | 1,601 |
  | institution | 2,764 | 2,764 |
  | authored | 937,877 | 930,846 |
  | coauthor_edge | 2,308,634 | 2,247,325 |
  | coauthor_supporting_work | 2,836,268 | 2,806,607 |
  | published_in | 296,476 | 296,476 |
  | has_topic | 11,952 | 11,952 |
  | affiliated_with | 14,613 | 14,602 |
  | resolves_to | 942,309 | 942,309 |
  | work_member | 296,549 | 296,549 |
  | researcher_metrics | 838,398 | 795,961 |
  | researcher_max_team_work | 918,453 | 878,610 |
  | component | 94,942 | 87,298 |
  | community | 211,074 | 200,645 |
  | researcher_community | 838,398 | 795,961 |
  | cross_community_edge | 719,719 | 737,066 |
  | researcher_bridge | 838,398 | 795,961 |
  | benchmark_pair | 20 | 20 |
  | path_hop | 80 | 81 |
  | path_length_sample | 178 | 176 |
  - I saw only part of the 32-table list in the log. Parquet files per table range from 4 to 36 in
    the lines I saw [V].
  - Every table carries these columns [R]: mode, window, exportRole, windowed,
    coreContractViolation, brokenRules, flaggedResearcherCount, metricsFlagScope.
  - possibleSame is never exported [V, invariants]. Bucket: the s3a://CHANGE_ME placeholder. No AWS
    calls.
  - Loaders BLOCKED-ON storage-engineer:
    - modules/storage/src/{main,test}/scala contain no visible files [V, ls].
    - neptune.json is a stub with status "BLOCKED-ON storage-engineer" [V]. It lists what
      storage-engineer must define and the core files the agent checked:
      - Graph.scala: GraphNode and GraphEdge JSON, not a bulk-load format
      - Enums.scala
      - StableIds.scala
    - The agent reports that Rag.scala has no vector record [R].

  Delta, true minus false:
  - Export rows [V by arithmetic on the V counts]: researcher -25,642; coauthor_edge -61,309;
    supporting works -29,661; cross_community_edge +17,347; path_hop +1; component -7,644.
  - Researcher summaries -42,437; community summaries -10,160; paper, topic and path summaries 0
    [V by arithmetic on the R splits].
  - Researchers by window -3,723 / -6,399 / -6,673 [R].
  - Largest component: 1000-2027 -10,795, but +1,944 / +3,413 / +3,471 in the three peer windows [R].
  - Job 9, per peer pair [R]:
    - Component share kept +0.045 / +0.058 / +0.059; component ARI +0.012 / +0.020 / +0.017.
    - Community share kept -0.009 / -0.022 / -0.018; community ARI -0.013 / -0.020 / -0.016.

  Cost [R; the per-step aggregation comes from the agent's StageSummary tool]:
  - 575 s; 2,061 stages; 17.35 GB shuffle read and 17.25 GB written.
  - researcher_summary write spilled 7.9 GB.
  - Longest steps: path_summary write 209 s of summed stage time; community_summary 63 s.
  - Export size 3.9 GB.

  ASSUMPTIONS [R]:
  - Non-windowed facts (nodes, AUTHORED, PUBLISHED_IN, HAS_TOPIC, AFFILIATED_WITH, RESOLVES_TO,
    work_member, paper and topic summaries) are partitioned under windowStart=1000/windowEnd=2027
    with windowed=false. Their researcher flags come from the 1000-2027 metrics row.
  - Mode-independent tables are written once per role.
  - Summary lists are capped at the top 5 (--summary-top-k).
  - RESOLVES_TO is exported as lineage only; mention nodes are not exported.

  RISKS:
  1. supportingWorksUri convention, needs review. The convention is
     `<target>/<role>/coauthor_supporting_work/<partitions>#edgeId=<id>`. Core's GraphEdge
     documentation says the URI must point at the edge's own list, never at a window-wide prefix
     [R]. An S3 GET ignores the fragment, so a reader must filter the partition by edgeId.
     storage-engineer should review this; domain-engineer may need to adjust the GraphEdge wording.
  2. Non-windowed tables use the 1000-2027 partition with windowed=false. A loader that reads the
     partition values alone could mistake them for baseline-window facts [I].
  3. Community numbers inherit the limits of label propagation (no general convergence guarantee,
     extra singletons). This is documented in the schema doc [R], which I did not read.
  4. Memory: the 7.9 GB spill; the secondary export roughly doubles storage [R].
  5. Still open from earlier rounds:
     - gitDirty = true: the code that ran is not in commit 4c5123cd [V, untracked].
     - Scala 2.13.18 locally vs 2.13.17 on EMR.
     - The EMR Hadoop version and us-east-2 availability are unverified.
     - docs/agent-runs/phase-06/ (an unowned path) is untracked [V].

  MANUAL ACTION REQUIRED:
  - Decide on routing storage-engineer: Neptune, DynamoDB, S3 Vectors and S3 formats, plus review of
    supportingWorksUri.
  - Supply a real --export-bucket and prefix before any upload.
  - Review and commit the untracked files (human only). Decide what to do with docs/agent-runs/phase-06/.

  BLOCKED-ON OWNER: storage-engineer, for the loader formats, the S3 key layout and the
  supportingWorksUri review. domain-engineer may follow for the GraphEdge documentation.

  BLOCKED-ON EVIDENCE: modules/storage has no source (ls [V], with only .gitkeep per the agent [R]).
  The core contracts define records but no bulk-load format (neptune.json filesChecked [V]).

  NEXT GATE: Human review of Round 4. Then route storage-engineer and decide on Round 5.

  NOT DONE:
  - Round 5.
  - Neptune, DynamoDB and S3 Vectors load files, and the S3 adapter.
  - Embeddings.
  - Uploads, EMR and AWS calls.
  - Git operations.
  - Writes to docs/agent-runs/.

  NOT VERIFIED BY ME:
  - PHASE6-ROUND4-SCHEMAS.md and all Scala code.
  - The manifests' internal contents beyond the hashes and the run-log examples. This includes
    deltaTrueMinusFalse.
  - All job 9 overlap values.
  - Per-mode splits of the summary not-available counts.
  - dynamodb.json, s3Vectors.json and s3.json.
  - The full 32-table list per role.
  - The per-step stage metrics and the spill figure.
  - Invariants other than those I grepped.