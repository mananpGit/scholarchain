# Phase 6 Round 5c: report

  Tags: [V] verified by the orchestrator against a file (method given); [R] reported by spark-engineer and not confirmed from a file by the orchestrator, so read every [R] as [?]; [I] inferred; [?] not confirmable
  from a file.

  Status note (added when filing): final/round-4/export/ remains the local export of record. Stage B (EMR, attempt a01) later reran all five rounds from the same jar; see stage-b/agent-report.md.

  ## OUTPUTS
  - Export of record: `modules/spark/target/phase-06/final/round-4/export/`
    - export-manifest.json sha256 `f94a9627f154ea00418bedcdbfa50830c7a807b2b86ae427cbecb8136e1b253c` [V: shasum]

  | Round folder (under final/) | Run ID | run-manifest.json sha256 | Time |
  | --- | --- | --- | --- |
  | round-1 | run:107f555c1f2fcd390ac3c599d8daff0a [R] | `31001f500da8aff80982c38966c84f5405cabe3be039066eaf05f0d24c9473bf` [V] | 770 s [R] |
  | round-2 | run:972631651818bd521286fea13cb34dd7 [R] | `16ab79b895850b6f472b9ae1249cef3b3c2473b993dff33fc24e7f662906d3ea` [V] | 498 s [R] |
  | round-2-flagged | run:cb3c983b29bf9a40bdc95bfb5717c0ac [R] | `98468da7a28e3dfc5ac1e50665cc6521b9bfeba361838ed692e79befc5395249` [V] | 481 s [R] |
  | round-3 | run:9ac4b2696c180e79ab8a7ef5a9bc20e2 [R] | `09200ce4d876f0c4d660e99937d6ed22ea4aa835327708b197b6236df2baec47` [V] | 425 s [R] |
  | round-4 | run:18ca9f7e08237412eb2e9e8f28b5fcb7 [R] | `91661e3e478d0d4d67a7aca03ee036d9e91f9d176e72c248861b376698992685` [V] | 491 s [R] |

  (The run IDs were later read from the manifests by jq during the Stage B comparison and match [V].)

  - Superseded and left unchanged: round-1, round-2, round-2-flagged, round-3, round-4, round-4-rerun and round-4-final [R].

  STATUS: COMPLETE

  OWNER: spark-engineer (all artifacts). The orchestrator only ran checks.

  WORK ORDER: Round 5c.
  - Repairs R1-R6.
  - Item 7: versions in every manifest.
  - Item 8: count the 162/199 pairs (report only).
  - Item 9: regenerate into final/.
  - Item 10: one `sbt check`.

  FILES CREATED / FILES MODIFIED (`git status --short` [V]; no change in the top-level entries):
  - ` M` modules/core/.../Bibliographic.scala and Graph.scala: earlier doc-only edits by domain-engineer. Round 5c did not touch core.
  - `??` docs/agent-runs/phase-06/: predates Round 5c; no agent wrote it.
  - `??` modules/spark/: PHASE6-ROUND1..4-SCHEMAS.md, src/main/scala/scholarchain/, src/test/resources/, src/test/scala/scholarchain/.
  - Created inside those untracked trees [R]:
    - main/.../phase6/InputLedger.scala, RunVersions.scala
    - test/.../phase6/Round5cSuite.scala
    - test/.../tools/PossibleSameCoauthorPairs.scala (read-only)
  - Modified [R]:
    - main/.../phase6/: ProvenanceCounts, ConstructionGuards, ExportChecks, Decode, Inputs, Round1GraphBuild, Round2GraphAnalytics, Round3GraphAnalytics, Round4Exports
    - test/.../tools/Round5aCompare.scala
    - PHASE6-ROUND4-SCHEMAS.md
  - New output folders under target/ (gitignored): final/{round-1, round-2, round-2-flagged, round-3, round-4}/, each with run-manifest.json, stage-metrics.tsv, physical-plans.txt, tables/, full-run-1.log,
  full-run-1.start, compare-with-*.log and commands-and-exit-codes.txt; round-4 also has export/.

  COMMANDS RUN:
  - spark-engineer: every command is logged in `final/<round>/commands-and-exit-codes.txt`. Repairs and item 8 are logged in round-1; the closing checks in round-4 [R]. `df -h` before starting: 414 GiB free [R].
  - Orchestrator:
    - `git status --short` (exit 0)
    - `shasum -a 256` on the 5 run manifests and the export manifest (exit 0)
    - read-only `grep` over the final/ logs, the comparison logs and the round-2 manifest
    - `sbt -batch check` (exit 0, 783 s)

  TEST RESULTS:
  - `sbt check`: exit 0 [V].
    - 1,314 tests passed, 0 failed: 543 + 361 + 153 + 71 + 186. 5 more than after Round 5b; they are Round5cSuite.
    - checkVersionLedger: 211 files clean.
  - Expected-fail run C, exit 1 [V: log line, 15:10:36Z].
    - Three temporary changes: a circular recount, undeclared-input detection turned off, and the null count forced to 0.
    - Four tests failed (R2, the R4 sidecar check, R6, and the R4 text/TSV recount) and 1 passed.
    - All three changes were restored; the suite then passed 71/71 [R], confirmed by the orchestrator's `sbt check` [V].

  VALIDATION RESULTS:
  - Hard failures: the full-run logs of round-1, round-3 and round-4 contain 0 FAIL lines [V].
  - Round 2 soft FAILs: round-2 and round-2-flagged each have 8 FAIL lines [V], all `core-researcher-metrics-contract` with `"hard": false`, the rows kept and flagged under the human's Round 2 option (c) [V:
  manifest]. 1000-2027 counts: 1,658 (refined) and 1,058 (full).
  - round-4 totals: hard 344/0, soft 2/0, guards 77/0 [R; later V by the re-review]. The drop from 407 hard checks is explained under "Final re-review" below.
  - Comparisons: all five comparison logs print `tablesDifferent=0` [V]. Tables equal: round-1 21/21 (3 empty on both sides), round-2 6/6, round-2-flagged 6/6, round-3 7/7, round-4 73/73 [R].
    - round-2 against the original round-2: compared over the common columns; the new columns are brokenRules and coreContractViolation [R].
    - round-4: equal row counts and hashes, `textChanged=0` in every sample read [V]; the summary column is left out of the hash and its text compared separately.
  - final/round-2 and final/round-2-flagged hold identical table data under the current code (the flag columns are always added); they differ only in run ID, inputUris and the comparison sections [R].
  - R1 guard reasons, R2 on-disk readback (`export-written-edge-readable`: 0 violations in 6 scopes), R3/R6 one inputRecordCount rule plus complete inputUris with `provenance-inputs-declared` and
  `provenance-inputs-read`, R4 independent recount (`InputLedger.recount`, `provenance-checked-equals-recount`) [R; 0 violations in all five runs].
  - inputRecordCount [R]: Round 1 14,801,474; Round 2 13,524,941; Round 2-flagged 21,369,747; Round 3 12,140,191; Round 4 26,571,861 (unchanged from Round 4, now matching the recount).
  - Item 7: every manifest records `scalaLibraryRuntime` 2.13.18 [R; later V for final/round-4 and the smoke run].
  - Item 8, the possibleSame-and-coauthor pairs [R; not recounted by the orchestrator]:

    | | Refined | Full |
    | --- | --- | --- |
    | Pairs | 162 | 199 |
    | Share an ORCID | 2 | 7 |
    | Share a source author key | 6 | 13 |
    | Share both | 2 | 7 |
    | Overlap the 20 same-author-key slot pairs | 5 | 12 |

    - All 20 slot pairs are coauthor edges between two different researchers in both modes.
    - jointPublicationCount, refined (count: pairs): 1:84, 2:42, 3:15, 4:6, 5:5, 6:3, 7:2, 8:1, 10:1, 13:1, 16:1, 29:1.
    - Full: 1:108, 2:48, 3:20, 4:4, 5:9, 6:2, 7:2, 8:1, 10:1, 16:1, 19:1, 27:1, 29:1.

  - Shuffle per round [R]:

    | Round | Read / write | Spill | Top steps |
    | --- | --- | --- | --- |
    | round-1 | 14.9 / 14.5 GB | none | coauthor edges 158 s / 134 s; refine clusters 48 s / 40 s |
    | round-2 | 44.0 / 44.0 GB | none | coreness 1000-2027 52 s / 48 s; components 47 s / 40 s |
    | round-2-flagged | 44.0 / 44.0 GB | none | same profile as round-2 |
    | round-3 | 52.2 / 52.2 GB | none | BFS 74 s / 71 s; communities 54 s / 47 s |
    | round-4 | 21.6 / 21.5 GB | 6,914 MB memory, 1,017 MB disk (write researcher_summary) | write path_summary 164 s; export invariants 61 s |

  ASSUMPTIONS:
  - inputRecordCount counts all record inputs as stored, before the mode filter. Run manifests and sidecars are listed in inputUris but not counted [R].

  RISKS (at the time):
  - Two RDD uses ship Scala library objects between JVMs (Decode's cached `RDD[Either]` and RefinedClustering's cogroup), so they need one scala-library on the cluster.
  - Local runs used scala-library 2.13.18, EMR has 2.13.17; the EMR classpath order was unverified. (Stage B later recorded 2.13.17 from /usr/lib/spark/jars.)
  - Round 1 sidecars list the run's inputs, not per-table inputs; per-table lineage survives only as `mainInputs` in the manifest.
  - The comparison's exclusion of the summary column from the hash is the agent's own rule; text changes were counted separately and were 0.

  MANUAL ACTION REQUIRED (at the time):
  - The scala-library pin decision (option C, pin 2.13.17, was recommended).
  - The single final commit by the human; gitDirty is true in every manifest.

  BLOCKED-ON OWNER: storage-engineer (loader formats). docs/agent-runs/ has no owner.

  BLOCKED-ON EVIDENCE: the EMR classpath order and a run of the packaged jar (both later produced by the smoke test and Stage B).

  NEXT GATE: the short final re-review by code-reviewer.

  NOT VERIFIED BY THE ORCHESTRATOR:
  - The item 8 counts and the per-step shuffle figures.
  - That each round's upstream chain points to the new final/ run IDs (later V by the re-review).
  - The R5 doc text.

  ## Final re-review (code-reviewer, read-only)

  Verdict: APPROVE WITH CHANGES. All six R items fixed; no blocker; seven minors.

  - R1-R6: fixed, with file:line evidence (ConstructionGuards.scala:14-15 and :27-52; ExportChecks.scala:53-79 and Round4Exports.scala:2021-2030; ProvenanceCounts.scala:13-14 and InputLedger.scala:33-35; 
  InputLedger.scala:60-68 and ProvenanceCounts.scala:57-60; recording points in Decode, Inputs and the four runners). Line numbers are as of Round 5c; Round 5d comment edits shifted Round4Exports.scala below line 
  2020 and ExportChecks.scala below line 66 by 2.
  - Hard checks 407 to 344: 73 per-scope circular `provenance-input-record-count` entries and one moved entry removed (74); 6 `export-written-edge-readable` and 5 run-level audits added (11). 407 - 74 + 11 = 344. 
  The orchestrator confirmed by grep: `provenance-input-record-count` appears 73 times in round-4-final's log and once in final/round-4's; `export-written-edge-readable` 6 times [V]. No real check lost; 
  per-sidecar detail moved into one audit.
  - Upstream references: every final round cites final/ run IDs and sha256 values; no superseded prefix appears in any final manifest [V: grep].
  - R4: now independent of the value it checks (separate re-read of every input).
  - R5: RDD inventory accurate and complete (six files); no encoders, `spark.implicits`, `.as[`, toDF or toDS.
  - Item 8, shared ORCIDs: expected, not a clustering defect ("share an ORCID" compares member mentions; same-record coauthors are kept apart by `sameRecordCoauthorsReject`; anchor-sharing components fall back to 
  mention IDs). Totals 162/199 match the Round 4 manifest; the per-category numbers are internally consistent but unverified.
  - Q7 (EMR blockers): none new; the packaged jar had not run; scala-library open.
  - Minors m1-m7 (all spark-engineer): m1 stale "round-4-final run" bucket line; m2 sidecar audit records no count; m3 shared summing function in Rounds 2-4; m4 row-count half of `export-written-edge-readable` 
  compares two reads; m5 doc should say EMR loads the cluster's scala-library first; m6 "66 tests" text; m7 Round 1 writes inputRecordCountRecount as a string. Handled in Round 5d.

