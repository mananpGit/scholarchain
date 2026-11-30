STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Human-authorised follow-up. N1: B version 2 run-2 elimination note. N2: one wording for the A run 3 round count. N3: mark the suites-ran claim as inferred. New "## 26. Technology choices" section in
  reports/final-report.md, after section 25, with a Contents entry and pointers from sections 13 and 23.
  FILES CREATED: none
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/reports/final-report.md, /Users/mananpatel/CS441/scholarchain/docs/demo-script.md
  COMMANDS RUN: read-only sed -n, grep, and ls, all exit 0. Files read: course-spec (lines 405-432, 2890), STORAGE-DESIGN.md (13-17, 32-38, 81-92, 444-448, 683-693, 1423-1432), runtime README (44-60, 66-92, line
  17), hadoop README (28-34, 58-65), Dependencies.scala (16, 27, 96-101), Dockerfile (1-16), storage/variables.tf (line 2), build.sbt (553-558), GATE06 l.9, GATE08 l.24, GATE15 l.21/24/25, docs/agents.md
  l.137/148, CLAUDE.md l.45/50/56, A-rr1 tables.md. Link targets checked with ls (exit 0). Nothing was searched recursively under infra/terraform; only named files were opened. Nothing was written under
  docs/agent-runs.
  TEST RESULTS: N/A (documentation only)
  VALIDATION RESULTS: Manual link check, no tool. All new link targets exist (Dependencies.scala, Dockerfile, storage/variables.tf, build.sbt, OpenSearchWiring.scala). Contents anchor #26-technology-choices
  matches the heading at line 272. The 25 spec sections keep their numbers, titles, and order.
  ASSUMPTIONS: (1) A recorded role or operating decision, such as STORAGE-DESIGN's store roles or the Neptune burst schedule, is reported but not counted as a reason for choosing the product, so such rows also say
  "rationale not recorded" for the product choice. (2) A CLAUDE.md rule states a requirement, not a reason.
  RISKS: Line 227 says "B version 2 run 2 round r2f" without a run ID, matching GATE15 line 25, so it needs no elimination note and was left unchanged.
  MANUAL ACTION REQUIRED: Human supplies rationales for the technologies marked "rationale not recorded", or accepts that SPEC line 2890 is partly met.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: code-reviewer re-review, then the human Phase 17 gate
  ## Changes, with line numbers (current file)

  ### reports/final-report.md

  **Line 36 (added):** `26. [Technology choices](#26-technology-choices)`

  **Line 52 (section 2 table, question 1, changed):**
  - Before: "Spark rounds 1-4 completed on EMR in experiment A run 3 ([derived tables](...tables.md))."
  - After: "Experiment A run 3 ran five Spark rounds on EMR as listed in the file (round-1, round-2, round-2-flagged, round-3, round-4), each COMPLETE, with 0 failed stages and 0 task failures ([derived
  tables](...tables.md))."

  **Line 124 (section 9, changed, N2):**
  - Before: "...and experiment A run 3 completed all five rounds again with 0 failed stages and 0 task failures ([derived tables]..."
  - After: "...and experiment A run 3 ran five rounds as listed in the file (round-1, round-2, round-2-flagged, round-3, round-4), each COMPLETE, with 0 failed stages and 0 task failures ([derived tables]..."

  **Line 167 (section 13, sentence added after "...a rationale from the human is pending."):** "Section 26 lists every technology with its recorded rationale or "rationale not recorded"."

  **Line 189 (section 17, inserted before "B version 2 run 2 (`20261128T061526Z-4cf5c1`) is quoted only from the Phase 15 gate:", N1):** "The gate never writes "run 2" next to a run ID. That run 2 =
  `20261128T061526Z-4cf5c1` is worked out by elimination from the Phase 15 gate. Line 21 ties the quota failure to `20261127T163210Z-011ff4`. Line 24 says the 24 vCPU quota "blocked B version 2 run 1", with an
  increase requested on 2026-11-27. Line 25 names "run 1" (scale-out never fulfilled, quota) and "run 2" (round r2f failed). So `...011ff4` is run 1, and the other run, `...4cf5c1`, is run 2."

  **Line 248 (section 23, sentence added after "...this report does not supply one."):** "Section 26 gives the per-technology record."

  **Lines 272-307 (new section "## 26. Technology choices"; appendix now starts at 309):**
  - Intro: it answers SPEC line 2890 ("The report must explain why each major technology is used"). It keeps "Project record" (file:line, quoted or closely paraphrased) separate from "Course requirement (spec line
  N)". It says "rationale not recorded" where no record gives a reason, and it treats an instructor approval as an approval, not a reason.
  - Table columns: Technology | Project-recorded rationale with citation | Course requirement, if any | Status. There are 21 rows (the full row text is in the file):
    1. Hadoop MapReduce: "rationale not recorded"; s3:// refusal reason quoted (hadoop README 30-32); spec 417, 1115; ran only locally (GATE15 l.32).
    2. Amazon EMR: "rationale not recorded"; "EMR (Phase 15): approved per run" (runtime README l.72); spec 417-418; Spark ran on EMR (GATE06 l.9), Hadoop never did.
    3. Apache Spark: "rationale not recorded"; spec 418, 1257.
    4. Neptune: role "a rebuildable projection of the Phase 6 export" (STORAGE-DESIGN l.14); "torn down the same day; never overnight" (runtime README 68-70); product choice "rationale not recorded"; spec 419,
  1442; deleted at teardown (GATE15 l.31).
    5. DynamoDB: role (STORAGE-DESIGN l.15); "DynamoDB holds no names and has no index by metric value" (l.1429); product choice "rationale not recorded"; spec 420.
    6. S3: "Yes, for every batch artifact" (l.13); product choice "rationale not recorded"; spec 416.
    7. S3 Vectors: role (l.16); ENHANCED "because the bucket is created after 2026-09-30" (l.446); product choice "rationale not recorded"; spec 421, 1442.
    8. OpenSearch: not used, three reasons quoted (STORAGE-DESIGN 683-690); spec 422 (optional); **Not implemented** (OpenSearchWiring.scala 5-23).
    9. DuckDB: "batch loader only: reads the Spark Parquet export without Hadoop" (Dependencies.scala l.98); kept off the services classpath (STORAGE-DESIGN 36-38).
    10. ECS Fargate: "rationale not recorded"; the single-task reason is in-memory state (runtime README l.78, 88-90; GATE10 20-21); spec 424; one service.
    11. API Gateway HTTP API: "for TLS and throttling" and "would need an NLB behind its VPC link (hourly cost)" (runtime README l.48, 54).
    12. Step Functions and SQS: "rationale not recorded"; gated (runtime README l.17); spec 425.
    13. Terraform: "rationale not recorded"; CLAUDE.md l.50 is a rule; spec 426, 1756.
    14. Docker and ECR: "rationale not recorded" for the products; pinning reason quoted (Dockerfile l.14); spec 428.
    15. Scala 3 and sbt: "rationale not recorded"; CLAUDE.md l.56 is a convention; spec 412-413, 994.
    16. uPickle and MUnit: "rationale not recorded" (Dependencies.scala l.16, 27); spec 414-415.
    17. Claude Code subagents and hooks: docs/agents.md l.137 (central policy file, fails closed) and l.148 (guardrail); spec 411, 896.
    18. claude-sonnet-5-5: "rationale not recorded"; approval, not a reason (GATE08 l.24); spec 423.
    19. voyage-4-lite: "rationale not recorded"; the same approval (GATE08 l.24); 1024 dimensions, cosine (STORAGE-DESIGN l.445); spec 423.
    20. Secrets Manager: "rationale not recorded"; CLAUDE.md l.45 is a rule; spec 429.
    21. Region us-east-2: "rationale not recorded"; "human decision: us-east-2" (storage/variables.tf l.2).
  - Two closing paragraphs:
    - **"What the record explains."** The store division (S3 as source of truth; Neptune and S3 Vectors rebuildable; DynamoDB for runtime records), OpenSearch rejected, DuckDB, API Gateway's HTTP API over REST to
  avoid NLB cost, and the central policy file.
    - **"What it does not explain."** The products with only the course stack (SPEC 409-431) as basis, the two model approvals not counted as reasons, and SPEC line 2890 partly met, with a human rationale pending.

  ### docs/demo-script.md

  **Line 74 (A5 Spark row, changed, N2):**
  - Before: ""Rounds" (round-1 to round-4 COMPLETE, with per-round `output_records_tables`, stages, tasks, 0 failed stages, 0 task failures) and "Steps"."
  - After: ""Rounds" (five rounds as listed in the file (round-1, round-2, round-2-flagged, round-3, round-4), each COMPLETE, with 0 failed stages and 0 task failures; per-round `output_records_tables`, stages,
  and tasks) and "Steps"."

  **Line 86 (A6, changed, N3):**
  - Before: "Not replayed in Phase 17. Both suites ran inside the Phase 17 `sbt check` (exit 0; docs/release-manifest.md section 8)."
  - After: "Not replayed in Phase 17. That both suites ran inside the Phase 17 `sbt check` (exit 0; docs/release-manifest.md section 8) is **inferred, not shown by a repo file**. The inference rests on
  `markTestRun`, which runs all Test-configuration suites (build.sbt lines 555-557), and on the check log, which was session-only and is not archived."

  ## Technologies marked "rationale not recorded"
  - **No project reason at all:** Hadoop MapReduce, Amazon EMR, Apache Spark, ECS Fargate, Step Functions and SQS, Terraform, Scala 3 and sbt, uPickle and MUnit, Secrets Manager, Region us-east-2.
  - **Approval only, no reason:** generation model claude-sonnet-5-5, embedding model voyage-4-lite.
  - **Pinning reason only, no reason for the products:** Docker and ECR.
  - **Role recorded, no reason for choosing the product:** Neptune, DynamoDB, S3, S3 Vectors.
  - **Recorded rationale (not marked):** OpenSearch (not implemented), DuckDB, API Gateway HTTP API, Claude Code subagents and hooks.

  ## Every citation used in this round
  - **course-spec.md:** lines 411, 412-413, 414-415, 416, 417, 418, 419, 420, 421, 422, 423, 424, 425, 426, 428, 429, 409-431, 994, 1115, 1257, 1442, 1756, 896, 2890.
  - **modules/hadoop/README.md:** 30-32.
  - **infra/terraform/runtime/README.md:** 17, 48, 54, 68-70, 72, 78, 88-90.
  - **infra/terraform/storage/variables.tf:** 2.
  - **modules/storage/STORAGE-DESIGN.md:** 13, 14, 15, 16, 36-38, 445, 446, 683-690, 1429.
  - **project/Dependencies.scala:** 16, 27, 98.
  - **packaging/services/Dockerfile:** 14.
  - **Other repository files:** OpenSearchWiring.scala 5-23; build.sbt 555-557; CLAUDE.md 45, 50, 56; docs/agents.md 137, 148, section 4.
  - **Phase gates:** GATE06 l.9; GATE08 l.24; GATE10 l.20-21; GATE15 l.21, 24, 25, 31, 32.
  - **Results and other docs:** experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1/tables.md ("Rounds"); docs/release-manifest.md sections 7 and 8.

  ## Gate result
  PASS for the link check and evidence review. Command replay: NOT RUN, because no commands were documented in this round.