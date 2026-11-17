# Phase 6 Round 5d: report

  Tags: [V] verified by the orchestrator against a file or command output (method given); [R] reported by spark-engineer and not confirmed from a file by the orchestrator, so read every [R] as [?]; [I] inferred;
  [?] not confirmable from a file.

  Status note (added when filing): the Round 5d wording fixes were confirmed by the final confirmation review after Round 5e (m1, m4, m5, m6 VERIFIED; m2, m3, m7 citations VERIFIED). The packaged jar built here
  was later smoke-tested by the user (Round 5e/5f) and run on EMR (Stage B).

  ## OUTPUTS
  - Spark fat jar: `modules/spark/target/scala-3.3.9/scholarchain-spark-0.1.0.jar`
    - Size 12,706,662 bytes, sha256 `0df545cfeda9c7c5f8d16428a831380fea1d4527fb9868994294940350eadcbb` [V: ls, shasum]; built 2026-11-15 11:56:43 CST [V: build log and stat].
  - Hadoop jar, built by the same alias: `modules/hadoop/target/scala-3.3.9/scholarchain-hadoop-0.1.0.jar` [V: build log]. Not hashed [?].
  - Doc and comment edits by spark-engineer: PHASE6-ROUND4-SCHEMAS.md, plus comment-only changes in Round4Exports.scala:2019-2022 and ExportChecks.scala:63-69 [R; the orchestrator read both comment blocks, V].
  - Evidence of record unchanged: `modules/spark/target/phase-06/final/`, export of record `final/round-4/export/`.

  STATUS: COMPLETE

  OWNER: spark-engineer for items 1-5. The orchestrator ran items 6-8 (commands only).                                                                                       

  WORK ORDER: Round 5d.
  - Fix the wording of m1, m4, m5 and m6.
  - Add a doc paragraph listing m2, m3 and m7 as accepted minors (human decision: accepted, no code change).
  - Run the scala-library 2.13.17 experiment (session setting only).
  - Run `sbt check`.
  - Build the jar with `packageJobs`; change nothing in the build.

  FILES CREATED: none.
  
  FILES MODIFIED (`git status --short` [V] unchanged; edited files sit inside already-untracked paths):
  - ` M` modules/core Bibliographic.scala and Graph.scala: earlier doc-only edits; Round 5d did not touch them.
  - Edited in this round [R]:
    - modules/spark/PHASE6-ROUND4-SCHEMAS.md
    - modules/spark/src/main/scala/scholarchain/spark/phase6/Round4Exports.scala, comment only (lines 2019-2022; grew by 2 lines)
    - modules/spark/src/main/scala/scholarchain/spark/phase6/ExportChecks.scala, scaladoc only (lines 63-69; grew by 2 lines)

  COMMANDS RUN:
  - spark-engineer [R], all exit 0 (times CST):
    - 11:30:11 `sbt -batch sparkAnalytics/scalafmt`
    - 11:30:21 `sbt -batch sparkAnalytics/scalafmtCheckAll sparkAnalytics/test`, 71 passed
    - 11:30:59 `sbt -batch checkVersionLedger`, 211 files
  - Orchestrator [V]:
    1. `sbt -batch 'set sparkAnalytics / dependencyOverrides += "org.scala-lang" % "scala-library" % "2.13.17"' 'export sparkAnalytics / Test / fullClasspath' sparkAnalytics/test`: exit 0, 33 s.
    2. `sbt -batch check`: exit 0, 723 s, completed 2026-11-15 11:56:33 CST.
    3. `sbt -batch packageJobs`: exit 0.
    4. Read-only jar inspection: `ls -l`, `shasum`; `sbt 'show sparkAnalytics/discoveredMainClasses' 'show sparkAnalytics/assembly/mainClass' 'show sparkAnalytics/assembly/fullClasspath'`; grep for spark-submit
  documentation.
    5. Refused by the fence or guard (nothing ran): `unzip -l` and `jar tf` (not on the orchestrator's allowlist); one grep whose `.*` regex looked like a secret file name.

  TEST RESULTS:
  - Item 6, scala-library 2.13.17 experiment [V]:
    - The test classpath held only `scala-library-2.13.17.jar`.
    - 71 passed, 0 failed, 0 errors, including Round5cSuite.
    - No NoSuchMethod, NoClassDefFound, AbstractMethod, IncompatibleClassChange or Linkage errors in the output.
  - Item 7, `sbt check` [V]: exit 0. 1,314 tests passed, 0 failed (543 + 153 + 361 + 71 + 186). checkVersionLedger: 211 files clean.

  VALIDATION RESULTS:
  - Items 1-5 [R; the orchestrator read only the two Scala comment blocks]:
    - m1: doc line 216 now names the Round 4 run of record (run:18ca9f7e08237412eb2e9e8f28b5fcb7, folder final/round-4, export final/round-4/export/) and marks round-4-final as superseded.
    - m4: the doc (lines 338-343) and both comments say the null-end and null-edgeId counts are a real check, the row-count half compares two reads of the same written files, and row non-vacuity comes from
  `export-rows-equal-input` (Round4Exports.scala:1771-1780).
    - m5: doc lines 439-445 say that on EMR the cluster's scala-library 2.13.17 is loaded first by default (spark.driver.userClassPathFirst and spark.executor.userClassPathFirst default to false), so the bundled
  2.13.18 is shadowed; the open risk is code built against 2.13.18 running on 2.13.17; expected but unverified on EMR until Stage B.
    - m6: `RunVersions.scala:29` is a string written into every manifest, so it was not changed; doc lines 494-499 note that its "66 tests" text predates Round5cSuite.
    - m2, m3, m7: accepted-minors paragraph at doc lines 514-527, with corrected citations (audit at Round4Exports.scala:2220-2230 after the comment edit; summing function at ProvenanceCounts.scala:20-26, called
  at :55).
  - Item 8, the packaged jar:
    - Excluded: the assembly classpath lists no Spark, Hadoop or AWS SDK jars [V: `assembly/fullClasspath`].
    - Included: spark, core and entity-resolution classes, `scala3-library_3` 3.3.9, `scala-library` 2.13.18, upickle, ujson, upack, upickle-core, upickle-implicits (4.4.3), geny 1.1.1, config 1.4.9, slf4j-api
  2.0.20 [V].
    - Main classes: `scholarchain.spark.phase6.Round1GraphBuild`, `Round2GraphAnalytics`, `Round3GraphAnalytics`, `Round4Exports` [V]. No Main-Class in the jar manifest (`assembly/mainClass` is `None`), so
  spark-submit needs `--class`.
    - Merge: 3 files merged by Rename and 13 by Discard (module-info and signature-file rules, project/Packaging.scala:28-34). No conflict errors. Only warning: "multiple main classes detected" [V].
    - Launch instructions: none existed at the time (no README; nothing under the PHASE6 docs, modules/spark/src or project/). The arguments were recorded only in the `commands-and-exit-codes.txt` logs, which use
  `Test/runMain` [V]. (Written in Round 5e as PHASE6-EMR-RUNBOOK.md.)

  ASSUMPTIONS:
  - Spark, Hadoop and AWS are excluded from the jar: inferred from the assembly classpath, because the fence blocked listing the jar's entries [I]. (Spark-engineer later scanned the zip directory in Round 5e and
  found no Spark or Hadoop classes [R].)
  - The m5 classpath-order wording is the work order's own text and was not checked against AWS docs [R].

  RISKS (at the time):
  - No launch documentation and no Main-Class.
  - slf4j-api 2.0.20 is bundled; EMR provides its own copy; probably harmless, unverified.
  - scala-library on EMR: the 2.13.17 experiment covered all 71 tests on the test classpath, not the packaged jar on EMR.
  - Line references in earlier reports to Round4Exports.scala after line 2020 and ExportChecks.scala after line 66 are off by 2 [R].
  - Provenance cites commit 4c5123c with `gitDirty: true` until the human commits.

  MANUAL ACTION REQUIRED (at the time):
  1. The scala-library pin decision.
  2. Who writes the spark-submit runbook (routed to spark-engineer in Round 5e).
  3. The single final commit.

  BLOCKED-ON OWNER: storage-engineer (loader formats). docs/agent-runs/ has no owner.

  BLOCKED-ON EVIDENCE: the jar's entry list (fence); the EMR classpath order and a run of the packaged jar (Stage B, human-submitted).

  NEXT GATE: Stage B preparation (Round 5e).

  NOT VERIFIED BY THE ORCHESTRATOR:
  - The doc text of m1, m5 and m6 and the accepted-minors paragraph (later VERIFIED by the confirmation review).
  - The jar's contents, entry by entry.
  - The Hadoop jar's hash.
  - Whether `packageJobs` rebuilt the Spark jar or reused cached pieces (the build reported "Built" at 11:56 and the file timestamp matches).

