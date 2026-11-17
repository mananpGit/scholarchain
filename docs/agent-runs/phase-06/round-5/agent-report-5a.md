# Phase 6 Round 5a: report
  
  Tags: [V] verified by the orchestrator against a file (method given); [R] reported by spark-engineer and not confirmed from a file by the orchestrator, so read every [R] as [?]; [I] inferred; [?] not confirmable
  from a file.

  Status note (added when filing): round-4-rerun was later superseded by round-4-final (Round 5b) and then by modules/spark/target/phase-06/final/round-4 (Round 5c), the export of record. RISKS 1 was decided in
  the Round 5b work order (decision M1): no run-ID hash change; provenance cites run ID plus manifest sha256 plus output folder.

  Summary: the read-only checks found no problems in the original export. The rerun matches round-4 table for table, apart from the corrected wording. `sbt check` passes on the final tree with 1,302 tests. One new
  finding needed a human decision: the rerun has the same run ID as round-4 (RISKS 1).

  ## OUTPUTS
  round-4-rerun, under modules/spark/target/phase-06/round-4-rerun/:
  - run-manifest.json: sha256 625951b8b5235fd3139e7e6cbec92bff7f125613b99016f16417c32b2815e2fb [V, shasum].
    Status COMPLETE [V, log]. Run ID run:2b6c587ab9776e2d9204fe059e3d7f38, the same as round-4 [R; see RISKS 1].
  - export/export-manifest.json: sha256 6d33f1dcae9222de420972761dfe53f8ffdac8b80e2d04c290ea26e52d8060c4 [V, shasum]
  - tables/, export/{primary-refined,secondary-full}/, export/load-manifests/ (still the BLOCKED-ON stubs [R])
  - stage-metrics.tsv, physical-plans.txt, full-run-1.log, full-run-1.start
  - compare-with-round-4.log
  - commands-and-exit-codes.txt
  - round-4/ was only read: its run-manifest sha256 is unchanged at 8ea88469…2108 [V, shasum]
  - Doc: modules/spark/PHASE6-ROUND4-SCHEMAS.md, updated [R; the orchestrator did not read the new text]

  STATUS: COMPLETE (Round 5a, steps 1-7). The code review, the Round 5 review and Stage B were not started.

  OWNER: spark-engineer for the implementation. The orchestrator (main session) routed the work, ran
  read-only checks and ran `sbt check`.

  WORK ORDER: Phase 6 Round 5a, repairs to the Round 4 export:
  - read-only checks 1a, 1b and 1c;
  - the same checks as hard invariants, with tests;
  - sort the two list tables within each partition;
  - step 4 figures;
  - plural wording fix, the singleton-community measurement and the loader-rules paragraph;
  - a rerun of the export only, compared with round-4.
  Mid-task fix routed by the orchestrator: the `/*` comment, then the formatting, in Round5aCompare.scala.

  FILES CREATED:
  - From `git status --short` [V]: no new top-level entries. The new files sit inside the
    already-untracked modules/spark/src/{main,test}/scala/scholarchain/.
  - New file names [R]:
    - main: phase6/ExportChecks.scala
    - test: phase6/Round5aSuite.scala
    - test: tools/Round5aCheck.scala and tools/Round5aCompare.scala (read-only tools)
  - Git-ignored outputs: see OUTPUTS.

  FILES MODIFIED:
  - From `git status --short` [V], ` M` entries: only the two domain-engineer comment changes from the
    previous order, modules/core/.../Bibliographic.scala and Graph.scala. Round 5a did not touch core
    [R; the diff stat is unchanged at 18+/13- per the earlier check, not re-diffed].
  - Spark files edited [R; untracked, so git cannot show the edits]:
    - CoreIds.scala: graphEdgeIdNoWindow, which calls core StableIds.graphEdgeId with window None
      and policy None.
    - ExportLayout.scala: SortedLists and sortForExport.
    - Summaries.scala: Counted, counted, PluralForms.
    - SummaryTables.scala: templates that pick the singular or plural form.
    - Round4Exports.scala: the sort and 3 new hard invariants per role.
    - Round4Suite.scala: one assertion updated from "path of 1 hops" to "path of 1 hop: ", and one
      assertion added. This is the corrected wording, not a weakening.
    - PHASE6-ROUND4-SCHEMAS.md.

  COMMANDS RUN (spark-engineer), read by the orchestrator from round-4-rerun/commands-and-exit-codes.txt [V]:

  | Start (UTC) | Exit | Seconds | Command | Note |
  |---|---|---|---|---|
  | 04:11:00 | 1 | 6 | Round5aCheck on round-4 | compile error: `export` used as a variable name; renamed |
  | 04:11:23 | 0 | 29 | Round5aCheck on round-4 | step 1: 0 violations |
  | 04:14:15 | 0 | 15 | Round5aSuite + Round4Suite | 17 passed |
  | 04:14:39 | 1 | 9 | Round5aSuite, 1a check disabled | expected fail; only the 1a test fails |
  | 04:14:58 | 1 | 9 | Round5aSuite, 1b check disabled | expected fail; only the 1b test fails |
  | 04:15:20 | 1 | 10 | Round5aSuite, 1c no longer compares with core | expected fail; only the 1c test fails |
  | 04:15:46 | 1 | 13 | Round5aSuite + Round4Suite, sort and plural disabled | expected fail |
  | 04:16:13 | 0 | 4 | scalafmt | |
  | 04:16:17 | 0 | 29 | scalafmtCheckAll + test | 59 passed |
  | 04:16:58 | 0 | 488 | Round4Exports rerun into round-4-rerun | same inputs and arguments as round-4 |
  | 04:25:36 | 0 | 4 | scalafmt | after the comment fix |
  | 04:25:40 | 0 | 36 | scalafmtCheckAll + test | 59 passed |
  | 04:26:16 | 0 | 3 | checkVersionLedger | 201 files |
  | 04:26:25 | 0 | ~800 | Round5aCompare round-4 vs round-4-rerun | the log ends "[success] Total time: 774 s" [V] |
  | not recorded | 0 | <1 | jq + diff of per-table file counts | identical |
  | 04:39:53 | 0 | 5 | StageSummary | |

  - The comparison ran after the comment fix and after the format/test pass at 04:25Z, so it used
    the fixed source [V by timestamps; the agent says the tool had never run before the fix].
  - Orchestrator: `git status --short`, shasum of 3 manifests, read the command log, grep on
    full-run-1.log and compare-with-round-4.log, `sbt -batch check`.

  TEST RESULTS:
  - `sbt check`, run by the orchestrator on the final tree: exit 0 [V].
    - Completed 2026-11-14 22:56:06 CST, 800 s.
    - checkModuleBoundaries "9 projects, all edges allowed".
    - checkVersionLedger "201 build/source files free of version literals".
    - Tests: 543 + 153 + 361 + 186 + 59 = 1,302 passed, 0 failed, 0 errors. The 59 are
      sparkAnalytics; 5 of them are new in Round5aSuite [R].
  - This run supersedes the Stop hook's 22:18 and 22:19 Round5aCompare formatting failures. It started
    at about 22:43, after the agent's last edits at 04:39Z (22:39 CST) [V by timestamps].
  - New tests [R; the orchestrator read no test code]:
    - 1a: an extra row, a row in the wrong window, a list row with no owning edge.
    - 1b: the count rule.
    - 1c: wrong endpoints; a windowed ID on a row that should have no window; windowed rows ignored;
      core rejecting a malformed ID.
    - Sorting within partitions, with the partition count unchanged.
    - Singular and plural wording, including a refusal of phrases that are not registered.
  - Expected-fail runs for each new behaviour: exit 1 in the log [V].

  VALIDATION RESULTS:
  Step 1, read-only on the unchanged round-4 export [R; the command exit code is V]:

  | Check | Table | Rows checked / violations (primary) | Rows checked / violations (secondary) |
  |---|---|---|---|
  | 1a | coauthor_edge (supporting rows 2,836,268 / 2,806,607) | 2,308,634 / 0 | 2,247,325 / 0 |
  | 1b | researcher_metrics (list rows 918,453 / 878,610) | 838,398 / 0 | 795,961 / 0 |
  | 1c | authored | 937,877 / 0 | 930,846 / 0 |
  | 1c | published_in | 296,476 / 0 | 296,476 / 0 |
  | 1c | has_topic | 11,952 / 0 | 11,952 / 0 |
  | 1c | affiliated_with | 14,613 / 0 | 14,602 / 0 |
  | 1c | resolves_to | 942,309 / 0 | 942,309 / 0 |

  These row counts equal the round-4 export counts verified earlier [V by comparison].

  Rerun invariants:
  - 405 PASS and 1 FAIL in full-run-1.log [V, grep -c]. The agent's split is 404 hard PASS / 0 FAIL
    and 1 soft PASS / 1 soft FAIL [R].
  - The only FAIL is export-bucket-configured (soft), because the bucket was the CHANGE_ME placeholder.
    This was expected [V].
  - New hard invariants, 14 instances, all with violations=0 PASS [V, grep]:
    - export-supporting-work-count: coauthor_edge, x2 roles
    - export-maximum-team-count: researcher_metrics, x2 roles
    - export-unwindowed-edge-id: authored, published_in, has_topic, affiliated_with and resolves_to,
      x2 roles

  Step 4 [R]:
  - Maximum supporting-work rows on one edge: 144 (refined) and 146 (full). Each equals the maximum
    jointPublicationCount.
  - Maximum rows per researcher in researcher_max_team_work: 22 in both modes.
  - Ties for the largest team explain the gap. In refined mode:
    - sum of maximumTeamWorkCount = 918,453, the exact row count;
    - of the 838,398 metrics rows, 77,525 have a count above 1, 736,139 a count of 1 and 24,734 a
      count of 0;
    - 77,525 + 736,139 + 24,734 = 838,398 [V by arithmetic].
  - Full mode: the sum is 878,610, equal to its row count; 79,395 rows have a count above 1.

  Singleton communities, measured (refined mode, window 1000-2027) [R]:

  | Singleton community kind | Count |
  |---|---|
  | Is also a singleton component | 14,684 |
  | Degree-1 researcher inside a multi-member component | 4,397 |
  | Degree 2 or more inside a multi-member component | 1,800 |
  | Total | 20,881 |

  - The total adds up [V by arithmetic], and 14,684 matches Round 2's count of singleton components.
  - Degree-1 nodes explain 4,397 of the 6,197 excess singletons.
  - The doc calls the tie-to-a-smaller-label mechanism "likely, not checked node by node". The cause
    for the 1,800 was not measured.

  Sorting [R, compare log lines]:
  - coauthor_supporting_work and researcher_max_team_work: 36 files per role.
  - 0 files out of key order, 0 lists spanning more than one file.
  - The orchestrator saw the line for secondary-full researcher_max_team_work [V]; the other three are [R].
  - File counts per table are unchanged, because the sort was done without a repartition [R].

  Rerun vs round-4 comparison [V, compare-with-round-4.log]:
  - "R5C tables old=73 new=73 onlyOld= onlyNew=" and "R5C tablesDifferent=0".
  - 73 table lines say "EQUAL" (grep -c); the orchestrator saw the row counts and hashes for about 25 of
    them. The comparison uses order-independent hashes over every column, including the partition columns.
  - 15 summary tables show "textDifferentAfterPluralNormalisation=0": 5 in tables/ and 5 per export
    role. For these the summary column is excluded from the hash; the facts and source columns are
    hashed and equal.
  - Rows whose text changed [R per role; the tables/ figures are V from the log lines seen]:

  | Table | tables/ (both modes) | Primary | Secondary |
  |---|---|---|---|
  | researcher_summary | 1,166,772 | 607,341 | 559,431 |
  | community_summary | 111,921 | 57,371 | 54,550 |
  | paper_summary | 80,662 | 40,310 | 40,352 |
  | topic_summary | 928 | 464 | 464 |
  | path_summary | 32 | 16 | 16 |

  Cost [R; from the agent's StageSummary tool]:
  - Rerun: 2,097 stages. Shuffle 17.78 GB read / 17.68 GB write; Round 4 was 17.35 / 17.25 GB. The
    increase comes from the new invariant joins.

  | Step | Time | Stages / tasks | Shuffle |
  |---|---|---|---|
  | write path_summary | 168 s | 96 / 527 | 1,440 MB |
  | write community_summary | 60 s | [?] | 836 MB read / 735 MB write |
  | export invariants | 38 s | 190 / 1,290 | 2,855 MB (was 2,423 MB) |
  | write researcher_summary | 29 s | [?] | 631 MB |
  | export coauthor_supporting_work (refined / full) | 8.5 s / 7.4 s | [?] | 932 / 912 MB |

  - researcher_summary also spilled 7.9 GB, as in Round 4 [R].
  - Longest single stage: 92 s [R].
  - Settings: local[8], -Xmx12g, 64 shuffle partitions.
  - The comparison logged a WindowExec "No Partition Defined" warning many times [V]. It comes from
    the read-only compare tool, not the export.

  ASSUMPTIONS [R]:
  - Sort: sortWithinPartitions on (partition columns, key), with no repartition. Lists in one file is
    measured, not guaranteed by the layout; the doc says so.
  - 1a and 1b use a full outer join, so list rows with no owning row count as violations.
  - 1c calls core StableIds.graphEdgeId with window None and policy None. A test checks that this
    matches the IDs Round 1 produced.

  RISKS:
  1. Run ID collision. round-4 and round-4-rerun share run:2b6c587ab9776e2d9204fe059e3d7f38,
     because the run ID hashes the config parameters and not the output URI. Their manifests differ
     by sha256 [V], so provenance should cite the manifest sha256, not the run ID alone. (Decided later,
     Round 5b decision M1: no hash change.)
  2. The cause of 1,800 singleton communities with degree 2 or more is unexplained, and is documented
     as such.
  3. The Stop hook's 22:18 `sbt check` ran while the rerun was in progress. The rerun still completed
     with exit 0 and matches round-4 [R; matching V].
  4. Open at the time:
     - the loader formats are BLOCKED-ON storage-engineer;
     - gitDirty=true, so commit 4c5123cd lacks the Phase 6 code [V, untracked];
     - Scala 2.13.18 locally vs 2.13.17 on EMR (later resolved by Stage B: EMR ran 2.13.17);
     - the EMR Hadoop version and us-east-2 availability were unverified;
     - docs/agent-runs/phase-06/ is untracked and has no owner [V].

  MANUAL ACTION REQUIRED (at the time):
  - Decide on RISKS 1, the run ID.
  - Review and commit the untracked spark files and the two core comment changes (human only).
  - Decide what to do with docs/agent-runs/phase-06/.

  BLOCKED-ON OWNER: none for this order. Loader formats remain with storage-engineer from Round 4.

  BLOCKED-ON EVIDENCE: N/A

  NEXT GATE: the deferred code review, after the human's review of this report.

  NOT DONE:
  - Code review, Round 5 review, Stage B.
  - Loader formats.
  - Run-ID change.
  - AWS calls.
  - Core edits in this order.
  - Writes to docs/agent-runs/.
  - sbt clean.
  - Git operations.

  NOT VERIFIED BY THE ORCHESTRATOR:
  - The Scala sources, the tests and the updated PHASE6-ROUND4-SCHEMAS.md text, including the
    loader-rules paragraph.
  - The step 1 per-table violation counts (only the exit code was seen).
  - The step 4 maxima.
  - The singleton split.
  - The per-role text-changed counts.
  - Three of the four sort-check lines.
  - The per-step shuffle figures.
  - That the manifest records the new invariants (the log was grepped, not the manifest).

