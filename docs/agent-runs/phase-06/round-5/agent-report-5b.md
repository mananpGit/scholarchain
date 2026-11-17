# Phase 6 Round 5b: report
  
  Tags: [V] verified by the orchestrator against a file (method given); [R] reported by spark-engineer and not confirmed from a file by the orchestrator, so read every [R] as [?]; [I] inferred; [?] not confirmable
  from a file.

  Status note (added when filing): round-4-final was later superseded by modules/spark/target/phase-06/final/round-4 (Round 5c), the export of record. RISKS 1 (scala-library) was settled in practice by Stage B:
  EMR loaded its own scala-library 2.13.17. RISKS 2 (Round 2 inputUris) and RISKS 3 (stale Rounds 1-3) were fixed in Round 5c (R6 and the regeneration into final/).

  Summary: all 14 items are covered and the export was rerun into `round-4-final/` with the real bucket name. `sbt check` passes on the final tree with 1,309 tests and no failures. Two things needed a human
  decision before the narrow re-review: the bundled Scala library version and a Round 2 input missing from provenance (RISKS 1 and 2).

  ## OUTPUTS
  round-4-final, under modules/spark/target/phase-06/round-4-final/ (export of record at the time):
  - run-manifest.json
    - sha256 7c927d96fea680998ba80bececd9cdef7f60d2e5bf524a6051d0175175df802f [V, shasum]
    - run:b42fe301b63a97468e67792e1086ab3b [R], status COMPLETE [V, log]
  - export/export-manifest.json, sha256 ad2e4b5ed69c0d45f8bc85234eb26a058f17bc9f5ae94a4bb878275d7b9a55e9 [V, shasum]
  - export/{primary-refined,secondary-full}/
  - export/load-manifests/: neptune.json, dynamodb.json, s3Vectors.json, s3.json. These are still
    BLOCKED-ON stubs, now carrying the URI convention and the loader rules [R].
  - tables/, stage-metrics.tsv, physical-plans.txt, full-run-1.log, full-run-1.start,
    compare-with-round-4-rerun.log, commands-and-exit-codes.txt
  - Provenance key per the M1 decision:
    - run ID run:b42fe301b63a97468e67792e1086ab3b
    - run-manifest sha256 7c927d96…802f
    - output folder round-4-final/
  - Earlier outputs, untouched: round-4/, round-4-rerun/, and the round-1, round-2-flagged and round-3 inputs.
  - Doc: modules/spark/PHASE6-ROUND4-SCHEMAS.md, updated [R; the orchestrator did not read the new text].

  STATUS: COMPLETE (Round 5b, items 1-14). The narrow re-review had not yet run.

  OWNER: spark-engineer. Orchestrator: routing, read-only checks, `sbt check`.

  WORK ORDER: Phase 6 Round 5b, repairs from the code review:
  - M2, M3, M4, M6 and M7;
  - minor findings m1, m3, m4, m5/m7, m6, m8, m9 and m10;
  - M1 and M5 documented as decided (M1: no run-ID hash change, provenance cites run ID plus manifest
    sha256 plus output folder; M5: RDD use accepted and inventoried);
  - a rerun of the Round 4 export only into round-4-final/, with bucket scholarchainmpate372-phase6
    (text only), compared with round-4-rerun.

  FILES CREATED
  - From `git status --short` [V]: no new top-level entries.
  - New files are inside the already-untracked modules/spark/src/{main,test}/scala/scholarchain/ [R]:
    - main, phase6/: ConfigArgs, ProvenanceCounts, ConstructionGuards (.scala)
    - test, phase6/: Round5bSuite.scala
    - test, tools/: AnsiProbe, CorenessProbe (.scala)

  FILES MODIFIED
  - `git status --short` [V] shows ` M` only on the two core comment files from domain-engineer.
    Round 5b did not touch core [R].
  - The spark files are untracked, so git cannot show their edits. The agent lists these as edited [R]:
    - Round1Config through Round4Config;
    - Round1GraphBuild, Round2GraphAnalytics, Round3GraphAnalytics, Round4Exports;
    - ExportChecks, ExportLayout, KCore, ShortestPaths, Summaries;
    - Round4Suite (`--git-dirty true` added to its parse fixture), Round5aSuite, Round3AlgorithmsSuite;
    - Round5aCheck, Round5aCompare, StageSummary;
    - PHASE6-ROUND4-SCHEMAS.md.

  COMMANDS RUN
  spark-engineer, from round-4-final/commands-and-exit-codes.txt. The orchestrator read the
  expected-fail and ANSI lines [V]; the remaining rows are [R].

  | Start (UTC) | Exit | Seconds | Command | Note |
  |---|---|---|---|---|
  | 06:12:57 | 1 | 10 | Round5bSuite before the KCore fix | expected fail M7: with ANSI off, coreness -1 |
  | 06:19:46 | 1 | 11 | Round5bSuite | expected fail run A, below |
  | 06:20:24 | 1 | 20 | Round5bSuite + Round5aSuite + Round3AlgorithmsSuite | expected fail run B, below |
  | 06:21:03 | 0 | 33 | scalafmtCheckAll + test | 66 passed, ANSI on (Spark 4 default) |
  | 06:21:45 | 0 | 29 | sparkAnalytics/test with -Dspark.sql.ansi.enabled=false | 66 passed; no test changes |
  | [?] | 0 | 617 | Round4Exports into round-4-final | log ends "Total time: 614 s", completed 00:33:56 CST [V] |
  | [?] | 0 | [?] | Round5aCompare, round-4-rerun vs round-4-final | |
  | [?] | 0 | [?] | final scalafmt, scalafmtCheckAll + test, checkVersionLedger | 66 passed; 207 files |

  - Expected-fail run A (exit 1) broke three things: gitDirty accepting a missing flag, unchecked
    URIs counted as 0, and the old manifest status. The M2, M3 and M4 tests failed.
  - Expected-fail run B (exit 1) broke four things: the on-disk check returning no rows, the sort
    removed, the old wording, and an inner hop join. The on-disk M6 test and the three repaired m8
    tests failed.
  - Orchestrator commands:
    - `git status --short`
    - shasum of the 2 manifests
    - grep on full-run-1.log, export-manifest.json, the 4 load manifests (each spelled out; the
      guard refused a glob) and compare-with-round-4-rerun.log
    - Read of project/Packaging.scala:18-40
    - grep for includeScala
    - `sbt -batch check`

  TEST RESULTS
  - `sbt check`, run by the orchestrator on the final tree: exit 0 [V].
    - Completed 2026-11-15 01:04:13 CST after 788 s.
    - checkModuleBoundaries: "9 projects, all edges allowed".
    - checkVersionLedger: "207 build/source files free of version literals".
    - Tests: 543 + 153 + 361 + 186 + 66 = 1,309 passed, 0 failed, 0 errors. 66 of them are
      sparkAnalytics, 7 of those new in Round5bSuite [R].
  - With ANSI off, all 66 sparkAnalytics tests pass and no other test changes [V, log line].
  - New and repaired tests [R; the orchestrator read no test code]:
    - M2: each config rejects a missing value, "yes" and "TRUE".
    - M3: the count rule.
    - M4: the manifest status.
    - M6: a possible-same pair planted in a written file is found, including with reversed hop ends.
    - M7: coreness of an isolated node with ANSI off.
    - m8: the hop test now plants a possible-same edge; the sort test reads the written files; the
      wording test expects "hops: not available".

  VALIDATION RESULTS
  Invariants
  - full-run-1.log has 486 PASS and 0 FAIL [V, grep]. The agent's split is 407 hard, 2 soft and
    77 construction guards; 407 + 2 + 77 = 486 [V by arithmetic].
  - export-bucket-configured: violations=0 PASS (soft); it was a FAIL before [V].

  Item results
  | Item | Result |
  |---|---|
  | M2 | ConfigArgs.gitDirty requires exactly true or false, in all four round configs [R]. |
  | M3 | inputRecordCount = 26,571,861 in the 2 sidecars sampled (coauthor_edge, window_profile) [V]; the agent says all 73 [R]. A new invariant, provenance-input-record-count, reads each sidecar back; its lines
  show PASS [V]. Rounds 1-3, round-4 and round-4-rerun still had 0, because they were not rerun. (Later found circular by the re-review, R4; replaced in Round 5c.) |
  | M4 | "FLAGGED" appears 0 times in export-manifest.json and in each of the 4 load manifests [V]. They now carry the ACCEPTED fragment convention and 4 loader rules [R]. |
  | M6 | 12 guard names are relabelled as construction guards and listed separately, each with its reason; a failing guard still fails the run [R]. The new real check, export-written-no-possible-same-edge,
  re-reads the written Parquet files and shows 0 violations in all 6 scopes (coauthor_edge, path_hop, cross_community_edge x 2 roles) [V]. |
  | M7 | A missing neighbour list now counts as empty, and coreness below 0 or null is a violation [R]. The manifest records spark.sql.ansi.enabled=true and sizeOfNull=true [R]. round-2-flagged has 14,684 degree-0
  nodes with coreness 0 and no negative values (CorenessProbe) [R], but the current code differed from the code that produced it. |
  | m1 | Shuffle figures are documented, and the earlier "7.9 GB spill" is withdrawn [R; table below]. |
  | m3 | The loader-rule wording now matches M4 [R]. |
  | m4 | The manifest records scalaLibraryLocal 2.13.18 and scalaLibraryEmrTarget 2.13.17 [R]. The fat jar bundles scala-library: project/Packaging.scala:21-38 has no includeScala override [V]; build.sbt:126-134
  applies those settings to sparkAnalytics [R]. |
  | m5, m7 | Documented [R]. |
  | m6 | The default prefix is scholarchain/phase-06/export [R]. |
  | m8 | All three tests fixed, each failing in expected-fail run B [V for exit 1]. |
  | m9 | The doc now claims a deterministic shortest path that is lexicographically smallest read from target to source, not from source to target [R]. |
  | m10 | Round 4 releases its caches; Round 1's Decode cache is only documented [R]. |
  | M1, M5 | Documented in the schema doc; the RDD API is used in 6 files, each with a reason given [R]. |

  Shuffle per run [R]
  | Run | Read | Write |
  |---|---|---|
  | round-4 | 17.35 GB | 17.25 GB |
  | round-4-rerun | 17.78 GB | 17.68 GB |
  | round-4-final | 21.61 GB | 21.52 GB |

  - Spill is now reported as two figures: memory spill 6,914 MB and disk spill 1,017 MB, both in
    "write researcher_summary" [R].

  Per-step metrics, round-4-final [R]
  | Step | Stage time | Shuffle read / write |
  |---|---|---|
  | write path_summary | 200 s | 1,440 / 1,440 MB |
  | job 11 export invariants | 78 s | 6,685 / 6,694 MB (2,855 MB in the rerun; this is the +3.84 GB) |
  | write community_summary | 60 s | 836 / 735 MB |
  | write researcher_summary | 42 s | 631 MB |
  | write paper_summary | 24 s | 680 MB |

  - 2,136 stages in total; the longest single stage took 107 s [R].
  - Settings: local[8], -Xmx12g, 64 shuffle partitions.

  Comparison: round-4-final vs round-4-rerun
  - Log [V]: "tables old=73 new=73 onlyOld= onlyNew=", "tablesDifferent=0", and 73 EQUAL lines.
  - The URIs were normalised before comparing: s3a://CHANGE_ME/scholarchain/phase-06/round-4/export
    to s3a://scholarchainmpate372-phase6/scholarchain/phase-06/export [R].
  - Summary text changed in 0 rows. Parquet file counts are identical, lists are sorted, and each
    list sits in 1 file [R].
  - Differences listed, none explained away [R]:
    - run ID (the bucket is in the config hash);
    - inputRecordCount, 0 to 26,571,861 in every sidecar;
    - a new constructionGuards key, with 8 names moved out of the invariants;
    - 3 new invariants;
    - new count keys, including job11.possibleSamePairsAlsoCoauthorPairs = 162 (refined) and 199 (full);
    - new version fields (ANSI, sizeOfNull, the Scala target, a fat-jar note);
    - totals from 404/0/1/1 to 407/0/2/0 plus 77 guards;
    - loaderRules and uriConvention added to the export and load manifests.
  - The 162 / 199 pairs are pairs that are both possibleSame and genuine coauthors. They are
    legitimate edges, which is why the on-disk check excludes real input edges [R]. They were
    edges in earlier rounds too [I].

  ASSUMPTIONS [R]
  - inputRecordCount is the sum of the checked row counts of the record inputs in each sidecar's
    inputUris. Manifests are excluded.
  - 2.13.17 as the EMR target comes from the work order; the repo did not record it.

  RISKS
  1. The fat jar bundles scala-library 2.13.18 [V], while EMR ships 2.13.17. Which version wins at
     run time was untested. (Stage B later recorded scalaLibraryRuntime 2.13.17 from
     /usr/lib/spark/jars in all five EMR manifests.)
  2. Round 2 reads coauthor_supporting_work but does not list it in its inputUris, so its
     inputRecordCount undercounts [R]. Fixing that changes Round 2's run ID; not done here (fixed in Round 5c, R6).
  3. The code in the working tree no longer matched the code that produced round-1, round-2-flagged
     and round-3:
     - config parsing;
     - provenance counts;
     - KCore;
     - the hop join in Round 3 (via ShortestPaths.hopEdgeIds) [R].
     Their outputs were not regenerated here (regenerated in Round 5c).
  4. The new on-disk check adds 3.84 GB of shuffle [R].
  5. Open at the time:
     - the loader formats are BLOCKED-ON storage-engineer;
     - gitDirty=true until the single commit;
     - docs/agent-runs/phase-06/ is untracked and has no owner [V].

  MANUAL ACTION REQUIRED (at the time)
  - Decide RISKS 1 (route to build-engineer?) and RISKS 2 (rerun Round 2 or accept?).
  - Accept or schedule regeneration of Rounds 1-3 under the current code (RISKS 3).
  - Commit once at the end (human only).

  BLOCKED-ON OWNER: none for this order. The loader formats stay with storage-engineer. The
  fat-jar question is for build-engineer.

  BLOCKED-ON EVIDENCE: N/A

  NEXT GATE: the narrow re-review of the Round 5b changes, against round-4-final.

  NOT DONE
  - Rounds 1-3 rerun.
  - Round 2 inputUris fix.
  - Build change for scala-library.
  - Loader formats.
  - AWS calls.
  - Core edits.
  - Writes to docs/agent-runs/.
  - sbt clean.
  - Git operations.
  - The re-review.

  NOT VERIFIED BY THE ORCHESTRATOR
  - The Scala sources and test code.
  - The updated schema doc: RDD inventory, guard list, loader rules, shuffle text.
  - inputRecordCount in the 71 sidecars not sampled.
  - The 77 guard names and their reasons.
  - The manifest version fields.
  - The per-step metrics.
  - build.sbt:126-134.
  - The CorenessProbe result.
  - That 26,571,861 equals the true checked input total.

