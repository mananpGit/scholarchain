# Phase 6 Round 5e: report

  Tags: [V] measured by the orchestrator in this round; [A] measured by spark-engineer in this round (reported, not re-measured by the orchestrator; read as [?]); [P] taken from an earlier report or manifest; [I]
  inferred; [?] not confirmable from a file.

  Status note (added when filing): the local jar smoke test (item 5) was run afterwards by the user and passed; it is recorded in round-5f/agent-report.md and in final-jar-smoke/commands-and-exit-codes.txt. The
  final confirmation review then found one major runbook defect (the SUBMIT prefix, M1) and minors m-a to m-f, all fixed in Round 5f.

  ## OUTPUTS
  - Runbook: `modules/spark/PHASE6-EMR-RUNBOOK.md`, 668 lines, sections 0-9 [V: wc, headings].
  - Smoke log: `modules/spark/target/phase-06/final-jar-smoke/commands-and-exit-codes.txt`, recording the failed attempt; the folder held no run output [V].
  - Jar: sha256 still `0df545cfeda9c7c5f8d16428a831380fea1d4527fb9868994294940350eadcbb` [V]; not rebuilt.
  - Evidence of record: `final/` unchanged.
  - Smoke-test comparison: none in this round, because the smoke test did not run.

  STATUS: BLOCKED-ON. Items 1-4 and 6 complete. Item 5, the local jar smoke test, did not run.

  OWNER: spark-engineer for items 1-5. The orchestrator ran item 6 and the checks.

  WORK ORDER: Round 5e, Stage B preparation: runbook, upload set, output handling, failure and canary notes, local jar smoke test, then `sbt check`. No code change (not even comments), no jar rebuild, no core
  edits, no AWS calls, no EMR submission.

  FILES CREATED (`git status --short` [V]):
  - `?? modules/spark/PHASE6-EMR-RUNBOOK.md` (new)
  - `target/phase-06/final-jar-smoke/commands-and-exit-codes.txt` (target/ is gitignored)

  FILES MODIFIED: none in this round [V].

  COMMANDS RUN:
  - spark-engineer, logged with UTC times in the smoke log [V: read by the orchestrator]:
    - `shasum` of the jar at 18:21:27Z and 18:32:10Z: unchanged.
    - `df -h`: 399 GiB free.
    - `sbt -batch 'export sparkAnalytics/Compile/externalDependencyClasspath'`: exit 0, 3 s, 212 entries, 203 used.
    - Read-only du, ls, jq, grep, find and stat.
    - `java @…/java-smoke.args`: BLOCKED by the fence ("command not in this agent's Bash allowlist").
    - `spark-submit --version`: exit 127, not installed.
  - Orchestrator [V], read-only except `sbt check`:
    - `git status --short`, jar `shasum`, `stat` of the sources, the jar and the final/round-4 manifest, `du -sk final/*`.
    - Reads of runbook sections 3.5-4.1 and 9, and of the smoke log.
    - `sbt -batch check`: exit 0, 790 s, completed 2026-11-15 12:46:32 CST.

  TEST RESULTS:
  - `sbt check` passed [V]: 1,314 tests, 0 failed (543 + 361 + 153 + 186 + 71); checkVersionLedger 211 files clean.
  - The smoke test did not run in this round.

  VALIDATION RESULTS:
  - Upload set (minimum; Round 1 reads it, Rounds 2-4 read EMR outputs):

    | Input | Files | Bytes |
    | --- | --- | --- |
    | Phase 5 resolved-entities: 2 tsv.gz and a sidecar | 3 | 71,681,607 [A/P] |
    | Phase 5 decisions: accepted, conflict, rejected and unresolved | 43 | 1,420,104,025 [P: manifest] |
    | J09 root `_provenance.json` | 1 | 15,936 [A] |
    | 9 J09 datasets | 81 | 6,244,287,135 [P: manifest] |
    | Total | 128 | 7,736,088,703 (about 7.20 GiB) [A] |

    - Can be left out (about 1.18 GiB) [A]: J09 enrichment-attribute (about 1.18 GiB) and citation (364 KiB); Phase 5 conflict-report, metrics and review-queue (about 1.1 MiB); `_job-parameters.json`, `_SUCCESS`
  and `.crc` files.
    - The J09 local path contains `+`, so the runbook maps the inputs to `inputs/er-run/run=…` and `inputs/j09/run=…`.
  - Sizes of the five outputs under final/ [V: du -sk], about 11.7 GiB in total: round-1 2,948,052 KiB; round-2 1,025,432 KiB; round-2-flagged 1,025,636 KiB; round-3 2,039,672 KiB; round-4 5,226,372 KiB.
  - Outputs written to S3 and read back by later rounds: round-1 (read by 2, 2-flagged, 3, 4); round-2 (by 2-flagged); round-2-flagged (by 3, 4); round-3 (by 4).
  - Local time and shuffle per round [A, summed from manifests and stage-metrics.tsv]:
    | Round | Run time (s) | Wall time (s) | Stages | Shuffle read / write (GB) | Disk spill |
    | --- | --- | --- | --- | --- | --- |
    | round-1 | 759.2 | 770 | 799 | 14.9 / 14.5 | 0 |
    | round-1 | 759.2 | 770 | 799 | 14.9 / 14.5 | 0 | 
    | round-2 | 488.4 | 498 | 3,313 | 44.0 / 44.0 | 0 |
    | round-2-flagged | 471.0 | 481 | 3,391 | 44.0 / 44.0 | 0 |
    | round-3 | 416.2 | 425 | 2,126 | 52.2 / 52.2 | 0 |
    | round-4 | 483.8 | 491 | 2,235 | 21.6 / 21.5 | 1.02 GB |
    
    Total about 43.6 minutes; longest stage round-4 `write path_summary`, 90.5 s.
  - Runbook findings checked by the orchestrator (reading the runbook, spot-reading code) [V]:
    1. `--master` is left out of the EMR runs (section 3.1): the runners call `builder.master(m)` whenever the argument is given, which would override yarn. `--master` is not part of the config hash or run ID.
  (Stage B manifests later recorded master `yarn`.)
    2. spark-submit settings (section 3.5): client deploy mode, driver 8g, 4 executors x 4 cores x 9g plus 1g overhead, dynamic allocation off, `spark.default.parallelism=8`, `spark.sql.shuffle.partitions=64`,
  ANSI and sizeOfNull pinned, UTC/locale/UTF-8 driver options, `userClassPathFirst` deliberately not set.
    3. Upstream values (section 4.0): copy `run-manifest.json` back, `shasum -a 256` it and `jq .runId`; never the S3 ETag. The EMR Round 1 `configHash` must equal the local `sha256:f1e919df…6da5`.
    4. Canary: round-1 (every later round depends on it; lowest shuffle, fewest stages).
    5. Fresh prefix: every attempt writes to `stage-b/<attempt>/…`. 
  - Jar contents [A, zip directory scan]: the four main classes and `reference.conf` present; no `META-INF/services` entries; no Spark or Hadoop classes.
  
  ASSUMPTIONS:
  - The EMR label, the cluster's Scala 2.13.17, and the bucket and region came from the work order and were not checked [A].
  - The cluster size was a proposal (1 m5.xlarge primary, 2 m5.2xlarge core); about 1-1.5 cluster-hours per attempt; no prices looked up [A].
  - EMR behaviour taken from AWS docs (S3A region set automatically from EMR 7.5.0 on; event-log default HDFS `/var/log/spark/apps`) [A].
  
  RISKS (at the time):
  1. The source changed after final/round-4 ran: Round4Exports.scala and ExportChecks.scala are timestamped 11:29:48 CST [V: stat], after the final/round-4 manifest (10:03:41) and before the jar build (11:56:43).
  This matches the Round 5d comment edits (spark-engineer's scalafmt at 11:30:11; both comment blocks read by the orchestrator). Only the smoke test could show the outputs are the same. (Later shown by the user's
  smoke test: same run ID and config hash, 73/73 tables EQUAL.)
  2. The packaged jar had never run anywhere.
  3. scala-library on EMR (cluster 2.13.17 ahead of the jar's 2.13.18).
  4. slf4j-api bundled [P].
  5. Every EMR-specific value untested.
  
  MANUAL ACTION REQUIRED (at the time):
  1. Run the smoke test (runbook section 9) as the human, or have factory-engineer draft a fence change for `java`.
  2. All uploads, EMR submissions and `aws s3 sync` commands are human-only.
  3. The scala-library pin decision and the single commit.
  
  BLOCKED-ON OWNER: item 5 on the human (or factory-engineer for a fence change); loader formats on storage-engineer; docs/agent-runs/ has no owner.
  
  BLOCKED-ON EVIDENCE:
  - `agent-fence: BLOCKED for agent "spark-engineer" (policy spark-engineer): command not in this agent's Bash allowlist: java @…/java-smoke.args`
  - `(eval):1: command not found: spark-submit` (exit 127)
  
  NEXT GATE: the local jar smoke test and its comparison with final/round-4, then the Stage B round-1 canary (human-submitted).
  
  NOT VERIFIED BY THE ORCHESTRATOR:
  - Runbook sections 4.2-8 line by line (later checked by the confirmation review: arguments match all five local runs).
  - The upload-set file counts and byte totals (later checked by the confirmation review: 126 files and 18 inputUris covered; bytes add up).
  - The time and shuffle sums.
  - The jar's zip contents.
  - Every EMR claim.
  - That the two Round 4 source files changed only in comments (the confirmation review read the edited regions as comment-only).
  
  ## Final confirmation review (code-reviewer, read-only, after the user's smoke test)
  
  Verdict: APPROVE WITH CHANGES. 
  - Round 5d: m1, m4, m5, m6 VERIFIED; m2, m3, m7 citations VERIFIED; edited regions comment-only.
  - Runbook: `--class` and every argument match the five local commands logs except `--master` and URIs; `--master` omission verified in code (Round1GraphBuild.scala:51, Round2GraphAnalytics.scala:121, 
  Round3GraphAnalytics.scala:100, Round4Exports.scala:142); upstream chain correct; upload set matches; fresh-prefix rule sound.
  - Smoke test (user's run): run ID run:18ca9f7e08237412eb2e9e8f28b5fcb7, status COMPLETE, 0 FAIL lines, tablesDifferent=0 with 73 EQUAL lines, `scalaLibraryJar` the packaged jar, `scalaLibraryRuntime` 2.13.18 [V
  by the orchestrator: grep and jq on both manifests, same config hash sha256:2914273c…a55c3].
  - Major M1: the section 3.5 SUBMIT prefix was a string with inner quotes expanded unquoted; every section 4 command would fail before writing anything.
  - Minors: m-a executor `-D` flags not set; m-b runbook and smoke log did not record the human's run; m-c hardcoded `a01` in copy-back and event-log commands; m-d retry rule needed hand-edited URIs; m-e
  `scalaLibraryLocal` reads `unknown` from the fat jar; m-f schema-doc shuffle tables belonged to round-4-final.
  - All fixed in Round 5f.
  
