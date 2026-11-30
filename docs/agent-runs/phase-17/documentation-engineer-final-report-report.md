STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Phase 17 final documentation step. (1) Write reports/final-report.md, restructured on the human's correction into the 25 sections of docs/course/course-spec.md lines 2860-2890. (2) Update
  docs/release-manifest.md with the am-5 commit d68c7db and a checksum row for the final report. (3) Turn the pending/(later) links to the final report and release manifest into normal links in the Phase 17 docs,
  remove the docs/report/final-report.md fallback wording, and mark the final report present plus the am-5 resolution in docs/deliverables.md.
  FILES CREATED: /Users/mananpatel/CS441/scholarchain/reports/final-report.md
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/docs/release-manifest.md, /Users/mananpatel/CS441/scholarchain/README.md, /Users/mananpatel/CS441/scholarchain/docs/architecture.md,
  /Users/mananpatel/CS441/scholarchain/docs/data-lineage.md, /Users/mananpatel/CS441/scholarchain/docs/evaluation.md, /Users/mananpatel/CS441/scholarchain/docs/demo-script.md,
  /Users/mananpatel/CS441/scholarchain/docs/runbook.md, /Users/mananpatel/CS441/scholarchain/docs/threat-model.md, /Users/mananpatel/CS441/scholarchain/docs/deliverables.md
  COMMANDS RUN: read-only git log/show, sed -n, grep, head, ls, cat -n over the repository (all exit 0 except as noted below). The fence refused four commands: one with cd, one with a for loop, one with sed -i,
  and one with $(...). Nothing ran for any of them, and I redid each with allowed commands or the Edit tool. One `ls docs/agent-runs/phase-17` exited 1 because the folder does not exist. The final link-target
  check, `ls -d <66 targets> >/dev/null`, exited 0. No sbt, AWS, network, or shasum.
  TEST RESULTS: N/A (documentation only; no tests run by this agent)
  VALIDATION RESULTS: Manual link check, no tool: all 66 unique relative file targets in reports/final-report.md exist (ls -d exit 0). All 13 README anchors it uses match README headings. All 27 internal anchors
  match its own headings. No "pending"/"(later)" link to the final report or release manifest remains in the 12 Phase 17 files (grep).
  ASSUMPTIONS: The "Final report structure" correction from the coordinator was relayed from the human, so it replaces the first structure. The docs/deliverables.md line 9 legend entry "pending: written later in
  Phase 17" is a status definition, not a link, so I left it under "make no other edits".
  RISKS: (1) docs/deliverables.md lines 22 and 146 still say test counts are `PENDING-STEP-2`, and README still has `TODO_EMAIL`. Both conflict with release-manifest section 8, but they were outside this work
  order's "no other edits" rule, so I did not touch them. (2) The final report is not independently reviewed yet; code-reviewer's verdict is pending. (3) The Lessons section (24) is labelled interpretation. (4) A
  few rationale statements rely on course-spec "Why" paragraphs, not project design notes. They are cited as SPEC lines.
  MANUAL ACTION REQUIRED: Human computes `shasum -a 256 reports/final-report.md` after commit and records it; human commits the Phase 17 docs. Human decides whether to fix PENDING-STEP-2 / TODO_EMAIL (route to
  documentation-engineer).
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: code-reviewer final read-only review, then human Phase 17 gate.
  ## 1. Task and scope
  - Done: tasks 1-3 as above, with the 25-section restructure.
  - Declined: none. I edited nothing in docs/agents.md, any constitutional file, or docs/agent-runs/**. I wrote nothing at docs/report/final-report.md.

  ## 2. Changes
  - **reports/final-report.md** (new). It has 25 numbered sections matching course-spec lines 2865-2889, written in paragraphs, plus an appendix with the Phase 17 release status and a link check.
  - **docs/release-manifest.md**:
    - Section 1 has a new row for `d68c7db` as the am-5 commit. The row lists the 4 touched files and says no code, tests, or build changed. It says the state the docs describe is unchanged from 1782097 and that
  `sbt check` ran on 1782097, not on d68c7db.
    - Section 9.1 has a new row: reports/final-report.md, "not recorded: computed by the human after commit".
    - The intro to section 9 notes that this row is the one exception to the orchestrator-computed values.
  - **README.md**: the Final report bullet is now a normal link with the fallback wording removed. In the Link check section, the "did not exist / marked pending" note was replaced.
  - **architecture.md, evaluation.md, runbook.md**: removed "(later)" and "(pending)" from the related links.
  - **data-lineage.md, demo-script.md, threat-model.md**: removed "(pending)".
  - **deliverables.md**: these rows now read present:
    - Section 1: Final report and Release manifest.
    - Section 2: the "Link to the final report" row.
    - Section 5: D18, with am-5, section 2.1, and d68c7db cited. D14 had its "release manifest is pending" sentence removed.
    - Section 6: `reports/`, with the am-5 resolution.

  ## 3. Evidence map

  **Section to main evidence files**

  | # | Section | Main evidence |
  | --- | --- | --- |
  | 1 | Problem and motivation | course-spec 23-25, 64; CLAUDE.md; GATE05 l.7 |
  | 2 | Research questions and metrics | course-spec 28-41, 66-80; modules/spark/PHASE6-ROUND2/3-SCHEMAS.md; A-rr1 derived tables.md; REPORT 3.2, 4, 6; g2-graph.json; GATE09 l.20; GATE06 l.40 |
  | 3 | Datasets and licenses | dataset-manifest.yaml (lines 112-119, 180-183, 525-528, 807-810, 968-971, 1107-1110); datasets/licenses/; course-spec 451; GATE04C l.10-11 |
  | 4 | Factory architecture | docs/agents.md sections 1, 6, 8; course-spec 850, 896; README agent catalog |
  | 5 | Authority and ownership | docs/agents.md header, sections 2, 2.1, 2.2; GATE03 l.46/103; GATE04 l.9; GATE12 l.11/42; GATE01 l.98-99 |
  | 6 | Human gates and repair loops | GATE03 34-36; GATE05 l.9; GATE08 50-52; GATE09 26-29; GATE10 25-29; GATE11; GATE13 l.8; GATE14 l.8/31; GATE16 l.25; GATE04B l.9 |
  | 7 | Hadoop | course-spec 1115; modules/hadoop/README.md; GATE04 l.39; GATE04C l.7; REPORT 3.5; GATE15 l.32 |
  | 8 | Entity resolution | course-spec 1208; GATE05 l.3-8, 32; g1-entity-resolution.json; REPORT 3.1, 5 |
  | 9 | Spark | course-spec 1257; PHASE6-ROUND1-4-SCHEMAS.md; data-lineage section 5; GATE06; A-rr1 tables.md |
  | 10 | Storage | course-spec 1358, 1442; STORAGE-DESIGN.md sections 1 and 17.3; GATE07 l.11; GATE14 l.13; GATE15 l.31 |
  | 11 | S3 Vectors and OpenSearch | STORAGE-DESIGN sections 1 and 9; OpenSearchWiring.scala 5-23; GATE08 l.24-28, 56; GATE09 l.22; release-manifest section 7 |
  | 12 | Runtime agents | course-spec 1492, 1500-1543; rag workflow classes (grep); GATE09 l.14-20, 33-34; release-manifest sections 6-7 |
  | 13 | Microservices and API | course-spec 1584, 1590-1620, 2830; docs/api.md; runtime README l.12, 46-55, 78; GATE10 l.20-21 |
  | 14 | Terraform | course-spec 1756; runtime README 6-16; service-limits section 1; GATE14 l.18, 22-23; release-manifest section 3 |
  | 15 | Automation | course-spec 994, 1881, 1964; GATE13 criteria 1 and 3; records/deployments, records/releases |
  | 16 | Security | threat-model.md; CLAUDE.md; GATE14 l.12 and item 12; docs/agents.md section 6 |
  | 17 | Elasticity | course-spec 2008; GATE15 Results 1/5; evaluation.md section 2.5; g5-performance.json; REPORT 3.5/4 |
  | 18 | Retrieval and answers | g3-retrieval.json; g4-answers.json; evaluation.md 2.3/2.4; REPORT 4/6; GATE16 l.11; GATE14 l.13 |
  | 19 | Factory evaluation | g6-factory.json; evaluation.md 2.6; GATE04 l.31/43; GATE04B l.13; GATE01 37-50; release-manifest sections 8-9 |
  | 20 | Costs | GATE06 l.16, 30-31, 34; GATE08 l.35-39; GATE14 l.13, 25, 34; GATE15 l.24, 33; p16 manifest resource_limits |
  | 21 | Failures | GATE06, GATE08 56-59, GATE14, GATE15 l.28 and Results 5, GATE16 l.29, 33-42; docs/incidents/ (.gitkeep only); threat-model section 0 |
  | 22 | Threats to validity | REPORT 6; evaluation.md 6; GATE15 l.8 |
  | 23 | Limitations | README optional components; GATE14 l.19; course-spec 2830; GATE15 l.11 |
  | 24 | Lessons | interpretation of the sections above, with no new figures |
  | 25 | Reproduction and cleanup | README sections; runbook sections 0-2 and 6; evaluation.md section 8; GATE15 l.11/31 |

  **Numbers in the report and their sources**
  - **Graph (section 2):** 14464 nodes, 53976 edges, 17763/17763 supported edges, and the small-graph test counts (path 4/4, component 3/3, k-core 6/6, bridge 2/2, community 4/4). Source: g2-graph.json and REPORT
  3.2.
  - **Scale and Hadoop:**
    - 9,396,720 candidate pairs (GATE05 l.7).
    - 11.9M pairs, 8.7M candidates, about 60% of DBLP records without an exact identifier (GATE04 l.39).
    - Candidates 8.69M to 9.40M, oversize blocks 1,507 to 1,732, run time 4,325 s to 4,712 s (GATE04C l.7).
    - Enrichment coverage about 1.35% (GATE04C l.11).
    - H: 5132.4 s wall time, 0 differing checksums, 0 rejected lines (REPORT 3.5).
  - **Entity resolution:**
    - Policy thresholds 0.90, 0.40, and the 0.60-0.90 LLM band (GATE05 l.3).
    - Held-out metrics: P 0.9091 [0.7884, 0.9641], R 0.8696 [0.7433, 0.9388]; probabilistic path 0.6 [0.3127, 0.8318]; works P 1 [0.7575, 1], R 0.6 [0.3866, 0.7812]; sample sizes 104, 38, 41
  (g1-entity-resolution.json and REPORT 3.1).
    - 8 missed same-work pairs (GATE05 l.32).
    - Silver blocking recall 0.7272 (REPORT 5).
    - Stratum-weighted work recall 0.78 (Phase 16 open item 6).
  - **Spark:** 5 EMR rounds with exit 0 (GATE06 "Runs" table); 6 of 8 Phase 6 gate items met (GATE06 l.40); A run 3 with 0 failed stages and 0 task failures (A-rr1 tables.md).
  - **Vectors:** 17,429 vectors, 88/88 shards, 0 rejected (GATE08 l.56); dimension 1024 (release-manifest section 7).
  - **Phase 9:** 53/53 benchmark cases and 43/43 adversarial attempts rejected (GATE09 l.33-34).
  - **Infrastructure:** 84 resources applied (52 base, 32 gated) (GATE14 l.22); image scan 0 CRITICAL, 14 HIGH (GATE14 l.12); 14 gates in scripts/check.sh (GATE13 criterion 1).
  - **Retrieval:** MRR 0.8234, 1, 0.2826 and recall@10 0.591, 0.8842, 0.2298 with n = 23, 16, 23; REPRODUCIBLE over 9 comparisons. Source: g3-retrieval.json and evaluation.md 2.3.
  - **Answers:** 136 requests, 60 answered per run, 37/32 all-verified, 20/24 none verified, 5/6 abstentions, 94/89 cited IDs. Source: g4-answers.json and evaluation.md 2.4.
  - **Performance and elasticity:**
    - Throughput about 0.33-0.37 rps and throttled fraction 0.25/0.375 (REPORT 4 and 3.5, g5-performance.json, g5-measured.csv).
    - F stop to healthy 28.8/36.5 s, outages 2.4/3.0 s (evaluation.md 2.5).
    - D2 max_running 1 (REPORT 3.5).
    - B version 2 figures 58.5/214.2/13.9/188.4 s and the 24 vCPU quota, quoted from GATE15 Results item 1.
    - r2f failed after 410 s with 26 task failures (GATE15 Results item 5).
    - 54 compressed logs, 4 corrupted (GATE15 l.28).
  - **Factory:** 8, 41, 18 (11 in phase 05), and 48 (g6-factory.json); 31 KNOWN OPEN gaps (GATE04 l.43); 12 intentionally failing tests (GATE11); review round counts as in section 6 of the report.
  - **Costs:** every figure in the section 20 table, from GATE06, GATE08, GATE14, and GATE15 at the lines listed; A run 3 estimate 2.202 USD against a 4.0 ceiling (evaluation.md 2.5).
  - **Phase 17:** sbt check exit 0, 8 summary lines, total 2494 (release-manifest section 8); the Phase 16 clean-checkout 2494 (g7-reproducibility.json).

  **"Not recorded" entries:**
  - Phase 17 cost.
  - The final bill after teardown.
  - Claude Code agent usage (tokens or USD) for every phase.
  - `sbt clean check` in Phase 17.
  - Terraform validate in Phase 17.
  - The final-report checksum, to be computed by the human after commit.

  **"Rationale not recorded" entries:** Voyage over other non-Bedrock providers; the `claude-sonnet-5-5` choice beyond the instructor's approval of the Anthropic API; ECS Fargate.

  **Claims I could not source, and so left out or marked:**
  - Per-researcher metric values and rankings: not in the published results, so the report cites none.
  - Which question D1 asked: not used.
  - The single-service deviation record: does not exist, and the report says so.
  - Live answerability of bridge questions: the report says "not answerable live" per GATE09.

  ## 4. Command replay
  I replayed no README or setup commands in this step; the existing README replay record stands. Commands I ran:
  - Read-only commands: exit 0.
  - `ls docs/agent-runs/phase-17`: exit 1 (absent).
  - `ls -d` over all link targets: exit 0.
  - Four commands refused by the fence (cd, for loop, sed -i, `$()`): not run.

  ## 5. Link check
  Manual link check, no tool: lychee and markdown-link-check are not installed.
  - reports/final-report.md:
    - All 66 unique file targets exist (`ls -d`, exit 0).
    - Its 13 README anchors match README headings (`grep "^## "`).
    - Its 27 in-file anchors match its own headings.
  - Edited docs: the only links I changed point to reports/final-report.md and docs/release-manifest.md, and both exist.

  ## 6. Gate result
  PASS for link check and evidence review. Command replay: NOT RUN in this step. No new commands were documented, and the prior README record stands.

  ## 7. Gaps for other agents (routing suggestions)
  - documentation-engineer (follow-up work order): fix `PENDING-STEP-2` in docs/deliverables.md lines 22 and 146 and `TODO_EMAIL` in README. The email needs to come from the human.
  - code-reviewer: the final read-only review. The report records it as pending.
  - factory-engineer: the `docs/agent-runs/**` ownership gap is still unratified.
  - Human: an instructor-approved deviation record for the single ECS service (course-spec 2830), if one exists; the checksum of the final report; a record of the Phase 17 cost and the final bill.