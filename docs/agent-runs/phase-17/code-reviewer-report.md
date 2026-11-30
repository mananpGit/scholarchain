STATUS: COMPLETE
  OWNER: code-reviewer
  WORK ORDER: Phase 17 final read-only review of the untracked Phase 17 documents (README.md; docs/api.md, architecture.md, data-lineage.md, deliverables.md, demo-script.md, evaluation.md, release-manifest.md,
  runbook.md, service-limits.md, threat-model.md, version-record.md; reports/final-report.md) at HEAD d68c7db, against the evidence state at 1782097. Priority A: close review of reports/final-report.md and
  docs/release-manifest.md.
  FILES CREATED: none
  FILES MODIFIED: none
  COMMANDS RUN: none (no shell; Read, Grep and Glob only. The GitHub MCP server failed to connect, so only local files were used.)
  TEST RESULTS: tests not verified by reviewer. I did not run sbt check. The Phase 17 sbt check output appears in no repository file (see "Claims not traceable to a file").
  VALIDATION RESULTS: I checked 39 numeric or identifier claims against their cited files, and all but the one listed under M1 matched. I checked all 25 section titles of the final report against
  course-spec.md:2864-2888, and they are present, in order, and verbatim. The 10 Phase 16 open items in docs/evaluation.md section 7 match the gate verbatim. The docs/api.md routes and error codes match
  ServicesApp.scala:41-50 and :267-281 and ApiError.scala:10-59. The 15 run IDs and their recorded manifest sha256 values match run-meta.json and index.json. All 22 dataset checksums and paths match
  datasets/dataset-manifest.yaml. All 3 image pins match project/Versions.scala:19-24. The image digests and the plan sha256 match records/releases/phase14-dev-77d3376.md:12-17. A pattern scan of the 13 Phase 17
  files found no account IDs, ARNs, bucket names, or hosts.
  ASSUMPTIONS: The git status snapshot from session start is current: only the 13 Phase 17 paths are untracked, and no tracked file is modified. I used it as the evidence that no constitutional file changed after
  d68c7db and that nothing was written under docs/agent-runs.
  RISKS: Several major factual or consistency errors would go into the graded submission (M1-M6). Part of the demonstration requirement list cannot be met offline (E1).
  MANUAL ACTION REQUIRED: (1) The human decides whether to supply a rationale for ECS Fargate and for the Claude and Voyage model choices (M5). Agents cannot invent one. (2) The human decides on a live window or
  an accepted offline substitute for the live demonstration items (E1). (3) The human fills TODO_EMAIL; it is intentional for now.
  BLOCKED-ON OWNER: documentation-engineer (all findings)
  BLOCKED-ON EVIDENCE: findings below, each with file:line and the evidence path
  NEXT GATE: documentation-engineer repairs M1-M6 (and the minor items at its discretion), then a code-reviewer confirmation pass, then the human gate and commit.

  ## 1. Scope reviewed
  I reviewed the 13 untracked Phase 17 files from disk at HEAD d68c7db. Priority A (reports/final-report.md and docs/release-manifest.md) was read in full and line-checked. In Priority B, I read README.md,
  evaluation.md, api.md and demo-script.md in full. version-record.md and part of deliverables.md were read in full. For architecture.md, data-lineage.md, threat-model.md, service-limits.md and runbook.md I read
  selected sections and their headings.

  ## 2. Verdict
  REQUEST CHANGES.

  ## 3. Findings
  
  ### Blocking
  None.

  ### Major
  
  **M1. reports/final-report.md:188 contradicts the Phase 15 gate, the Phase 16 report, evaluation.md, and the final report's own line 227 on which B version 2 run hit the quota.**
  - The line says "the second B version 2 run never scaled out because of the 24 vCPU quota".
  - GATE15 says the opposite. Line 21 puts the quota failure on run `...011ff4` (11-27), and line 25 says "B version 2 run 1 scale-out never fulfilled (quota)". Line 25 also puts round r2f in "run 2", which is the
  run `...4cf5c1` that has the clean cycle.
  - REPORT negative result 10 (phase-16-evaluation.md:406), evaluation.md:239, and final-report.md:227 all say "run 1".
  - This is also a paraphrase where the order requires B version 2 to be cited "only as quoted".
  - Fix: say "the other B version 2 run (run 1, `20261127T163210Z-011ff4`)" and quote the gate's wording.
  - Owner: documentation-engineer.

  **M2. The documentation-engineer row of the README agent catalog omits `reports/*` (README.md:470).**
  - README.md:447 says the owned paths come from `write_allow` in agent-policy.json.
  - agent-policy.json:124 is `["README.md", "docs/*", "reports/*"]`, and docs/agents.md:33 lists `reports/**` (am-5).
  - So the catalog misdescribes ownership after am-5.
  - Owner: documentation-engineer.

  **M3. docs/deliverables.md:53 is stale and contradicts docs/version-record.md:15, 28, 61-62 and docs/release-manifest.md section 10.**
  - It says "The client, Terraform binary, AWS CLI, Docker, and uv versions are 'not recorded: pending human-run command'".
  - The client, Java, Terraform and AWS CLI versions are now recorded as human-run on 2026-11-30.
  - Owner: documentation-engineer.

  **M4. The section 12 agent table in reports/final-report.md maps stages to the wrong code.**
  - Line 147: `QueryPlannerAgent` is defined in `Workflow.scala:129`, not `Plan.scala`.
  - Line 155 maps ClaimVerificationAgent to the `ClaimVerifier` object in `Verification.scala`. The workflow verifies with `TypedClaimVerifier` (`Typed.scala:650`, called at `Workflow.scala:645` per
  docs/data-lineage.md:143).
  - That mapping contradicts the report's own line 158 (typed claims "replaced a free-text verifier") and data-lineage.md.
  - The status list on line 155 also omits `DATASET_EXCERPT_UNVERIFIED`, which appears in D1 (phase-16-evaluation.md:283-284).
  - Owner: documentation-engineer.

  **M5. course-spec.md:2890 ("explain why each major technology is used") is only partly met.**
  - The final report gives a reason for MapReduce, Spark, entity resolution, the storage roles, S3 Vectors, Terraform, API Gateway and the agent factory, mostly by quoting SPEC "Why" paragraphs.
  - It states "rationale not recorded" for ECS Fargate (line 166) and for the generation and embedding model choices (lines 137 and 158).
  - Fargate is the runtime compute platform, so this is a gap in a "must". Writing "rationale not recorded" is honest, so the report should not invent a reason.
  - Owner: documentation-engineer, using human-supplied rationale (escalation).

  **M6. docs/demo-script.md does not cover every item of course-spec.md:2896-2917.**
  - Missing:
    - Item 17 has three parts. No segment shows the reproduction scripts, the agent replay instructions (README "Reproducing the agentic workflow"), or a clean-checkout bounded run (for example `LocalBoundedRun
  samples` from a clean clone).
  - Partial:
    - Item 4: A2 (demo-script.md:38) offers `validate-agents.sh --all` probe output, not a live dangerous-command hook blocking a probe. GATE01:58-62 records a usable `echo 'terraform destroy'` example.
    - Item 6: a human gate is shown, but no repair record, for example docs/agent-runs/phase-05/phase-05-evidence/repair-*.md.
    - Item 9: H is shown, but its counters are not named.
    - Item 10: no graph outputs are shown, only A's derived tables.
    - Item 16: only live segment B5 covers it. The offline unsupported-claim tests (ClaimVerifierSuite, FixRound4Suite) are not offered.
    - Item 22: B10 is live-only, and no offline inventory exists.
  - Live-only items 11-15 and 19: see E1.
  - Owner: documentation-engineer.

  ### Minor
  - **reports/final-report.md:184.** The security section cites only the Phase 14 scan (14 HIGH). It omits GATE15 open item 11, "Image scan counts HIGH 50, MEDIUM 67" (phase-15/human-gate.md:57).
  docs/threat-model.md does not mention either scan. Owner: documentation-engineer.
  - **reports/final-report.md:225.** It says the run and deployment failures are "also tabulated in docs/threat-model.md section 0". That section (threat-model.md:12-25) lists rule slips and fence findings, not
  the run and deployment failures. Owner: documentation-engineer.
  - **reports/final-report.md:41, 143.** Off-by-one SPEC citations. The central question is at course-spec.md:26, not "lines 23-25". The audit stage is at :1548, not within "1500-1543". Owner:
  documentation-engineer.
  - **reports/final-report.md:130, 170, 178.** Quotes change the SPEC's capitalisation: "graph traversal ..." (spec :1442 "Graph"), "manual cloud assembly ..." (:1756 "Manual"), "authoring infrastructure ..."
  (:1964 "Authoring"). This is a nit. Owner: documentation-engineer.
  - **reports/final-report.md:73.** "Grew by five amendments" counts am-1, which is the base matrix. Four amendments were added. Owner: documentation-engineer.
  - **reports/final-report.md:200.** It cites "GATE16 'Human decisions'" for the 10-item hand-check sample having no verdicts. That gate section does not mention the sample; REPORT section 3.6 does. Owner:
  documentation-engineer.
  - **docs/release-manifest.md:176, README.md:197, docs/demo-script.md:44: "the unlabelled lines cannot settle it."**
    - In Phase 16 the hadoop totals line was "passed 360, skipped 1, total 361" (g7-reproducibility.json `sbt_totals_lines`).
    - In Phase 17 no printed line shows a skip, and line 3 reads "Passed 361".
    - That observable difference from Phase 16 should be stated, even though the lines are not labelled by project.
    - Owner: documentation-engineer.
  - **docs/release-manifest.md:201-203.** The zsh `**/*` glob skips dotfiles and sorts by the locale's collation, so the run-directory checksums depend on shell options and locale. To be reproducible, the method
  needs `LC_ALL=C` (or the locale used) and the zsh options. Owner: documentation-engineer.
  - **docs/demo-script.md:6 and :77-90.** The live label says "torn down as of Phase 16 (cost cap)", while every other doc says torn down after Phase 15 (GATE15:11), and the label differs from the standard "not
  replayed: needs the live stack" wording. Owner: documentation-engineer.
  - **README.md:143-151 and :204-214.** The `sbt fmt`, `packageJobs`, `dockerLocal` and per-project test commands carry no per-command replay label. They are covered only by the blanket statement at README.md:558.
  README.md:198 cites demo-script.md instead of g7-reproducibility.json. Nit. Owner: documentation-engineer.

  ## 4. Verification
  VERIFIED here means I read the evidence myself.

  **Final-report structure and gate citations**
  - Final-report sections 1-25, titles and order versus course-spec.md:2864-2888: VERIFIED.
  - GATE05:3, 7, 9, 32; GATE04:8, 9, 31, 39, 43; GATE04C:7, 10, 11; GATE04B:9, 13; GATE03:34-36, 46, 103; GATE06:16, 30-34, 40, 42; GATE08:24-28, 35-39, 50-52, 56-59; GATE09:14-22, 26-29, 33-34; GATE10:20-21,
  25-29; GATE11 "Fix rounds"; GATE12:11, 42; GATE13:8 and criteria 1 and 3; GATE14:8, 12, 13, 18, 19, 22, 23, 25, 31, 34, open item 12; GATE15:11, 21, 24, 25, 28, 31-33 and open items 1-10; GATE16:11, 20, 25, 29,
  33-42; GATE01:37-50, 98-99; GATE07:11: all VERIFIED.

  **Numbers against REPORT**
  - Every final-report number taken from REPORT sections 3.1-3.7 is VERIFIED against phase-16-evaluation.md. This covers ER precision and recall with CIs, the graph counts, MRR and recall@10, the D1 counts,
  throughput and throttle fractions, F means, H wall time, A cost, g6 counts, and 2494.

  **Other cited files**
  - STORAGE-DESIGN.md sections 1, 9 and 17.3; OpenSearchWiring.scala:5-23; hadoop README.md:30-33; runtime README.md lines 6-16, 46-55, 78 and 838-844: VERIFIED.
  - The SPEC "why" quotes at :64, 451, 850, 896, 994, 1115, 1208, 1257, 1358, 1442, 1492, 1584, 1756, 1881, 1964, 2008 and 2830: VERIFIED. Capitalisation differences are noted under Minor.

  **Release-manifest checks**
  - Section 2 versus the release record lines 9-17 and Versions.scala:19-24: VERIFIED.
  - Section 3 versus the release record line 12, the deployment record line 16, and GATE14:23: VERIFIED.
  - Section 4: 22 paths and checksums versus dataset-manifest.yaml lines 50, 106, 302-352, 398-450, 610-724, 849-911, 1017-1052 and 1157-1178: VERIFIED.
  - Section 5: 15 run directories, raw and derived, with `manifest_sha256`, `git_commit_under_test` and `dataset_manifest_version`, plus p16 index.json:45 and :66: VERIFIED.
  - Section 6: Versions.scala:18, 37, 40, 48, 65, 76, 107, 116, 123; Typed.scala:285; SemanticRender.scala:26: VERIFIED.
  - Section 7: reference.conf:133-139, variables.tf:342, LlmClient.scala:90 and benchmark-v1.json:55: VERIFIED. D1 `modelId` equals claude-sonnet-5-5 on 60 of 60 result lines per run: VERIFIED (count only).
  - Section 8: build.sbt:537-561 step list VERIFIED. The sum of the 8 lines is 2494 (arithmetic VERIFIED). The lines themselves are UNVERIFIED (no repository file). The P16 suite tally of 22/11/11/31/15/12/39/17
  is VERIFIED against g7-reproducibility.json.
  - Section 9: every path named exists. The `.gitkeep` count of 3 is VERIFIED. The checksum values are UNVERIFIED (I cannot recompute them). The method is stated, with the caveat in Minor.
  - d68c7db's file list: UNVERIFIED by git. The on-disk am-5 content in agent-policy.json:124, docs/agents.md:33 and :89, documentation-engineer.md:3 and :15, and validate-agents.sh (5 mentions of "reports") is
  consistent with it.

  **Priority B docs**
  - evaluation.md tables versus REPORT sections 3.1-3.7: VERIFIED.
  - api.md versus ServicesApp.scala and ApiError.scala: VERIFIED.
  - README catalog: 18 rows match the 18 .claude/agents files, and the columns match course-spec.md:818: VERIFIED. The ownership error is M2.
  - README "Reproducing the agentic workflow": the 11 steps match course-spec.md:822-833: VERIFIED.
  - Student name Manan Patel and literal TODO_EMAIL (README.md:11): VERIFIED.
  - Optional components not implemented (README.md:390-405), including OpenSearch: VERIFIED against the cited files. That covers OpenSearchWiring.scala, run-bounded-pipeline.sh:38 `SUBMIT_ENABLED=false`,
  `.github/workflows` holding only `.gitkeep`, and `docs/incidents` holding only `.gitkeep`.
  - Model ID claude-sonnet-5-5 agrees across README, architecture.md, version-record.md, release-manifest.md and the final report: VERIFIED.
  - Single ECS service versus course-spec.md:2830 is stated consistently in README:437, the final report (166, 247), deliverables:153 and architecture.md:145: VERIFIED.
  - The Phase 17 sbt test counts are stated consistently across README, release-manifest, demo-script and deliverables: VERIFIED (consistency only).

  ## 5. Ownership and boundary audit
  - All 13 Phase 17 paths are in documentation-engineer's territory (agent-policy.json:124, after am-5). This is VERIFIED.
  - Nothing is under docs/agent-runs/phase-17 (Glob found none), and the git status snapshot shows no untracked or modified file under docs/agent-runs or in the constitutional files. This is VERIFIED from the
  snapshot.
  - The module-boundary descriptions in architecture.md:15-45, README.md:55-67 and final-report.md:81 match the CLAUDE.md table.
  - Ownership descriptions match docs/agents.md section 2, except M2. README.md:96 calls docs/agent-runs "human-owned". That is consistent with docs/agent-runs/README.md:7, and docs/agents.md 2.2 says "no owner";
  final-report.md:81 states the gap correctly.

  ## 6. Escalations for a human
  - **E1 (demonstration).** Items 11-15 and 19 of course-spec.md:2896-2917 (Neptune query, DynamoDB record, S3 Vectors query with source pointers, full API query, evidence and explain endpoints, CloudWatch
  dashboard) can be shown only with a reopened live window. The spec says the demo must not rely "only on prerecorded screenshots". The human decides between a bounded live window (cost) and an instructor-accepted
  substitute.
  - **E2 (rationale).** The rationale for ECS Fargate and for the choice of claude-sonnet-5-5 and voyage-4-lite is not recorded anywhere (M5). Only the human can supply it.
  - **E3 (security).** GATE15 open item 11 records 50 HIGH image findings, while the docs cite only the Phase 14 figure of 14 HIGH. The human decides how it is presented.
  - No secret, account ID, bucket name, host, or raw data row was found in the Phase 17 files.

  ## Claims not traceable to a file
  All are "sourced to session statement, no repo file" unless noted otherwise.
  1. **Phase 17 sbt check run.** docs/release-manifest.md:157-175, README.md:176-196 and 205, docs/demo-script.md:43, docs/deliverables.md:22 and 146, and reports/final-report.md:204 and 275 state the
  test-engineer run: exit 0, the 8 summary lines, 741 s, about 12.5 minutes, 158 suite lines, the per-package tally, and "every step printed [success]". Sourced to session statement, no repo file; the log is
  session scratch. I looked in the repository, experiments/results and records.
  2. **Orchestrator's sum of 2494.** release-manifest.md:172 and README.md:193. The arithmetic is verifiable, but the inputs are as in item 1.
  3. **HEAD at step 3.** release-manifest.md:13, "git HEAD at Phase 17 step 3 (orchestrator work order)": session statement.
  4. **d68c7db file list.** release-manifest.md:14 states the list of files d68c7db touches, from `git show --stat` run by documentation-engineer: session statement. The on-disk content is consistent with it.
  5. **Section 9 checksums.** All values in release-manifest.md:189-223, plus "30 run directories hold 526 files" and "glob count equals the find count" (:203), were computed by the orchestrator: session
  statement.
  6. **Human-run toolchain versions.** release-manifest.md:231-234, version-record.md:15, 28, 61 and 62, and README.md:112 and 487 give the Claude Code 2.1.332, Java 17.0.20, Terraform v1.16.6 and aws-cli 2.38.3
  outputs: human-run, session statement.
  7. **Phase 17 model.** version-record.md:16, "Opus 5.5 (claude-opus-5-5)" for the Phase 17 orchestrator and documentation-engineer: session statement (work order).
  8. **documentation-engineer command outputs.** version-record.md:27, 31, 32, 34, 69-75 and 94-97, and README.md:554-556 give the `sbt --version`, `sbt projects`, `which ...` and `jq` outputs and exit codes:
  documentation-engineer session statement, no repo file. The `jq` result (no `model` key) is consistent with my Grep of .claude/settings.json and the agent files, which found no `"model"` or `model:` line.
  9. **git diff in the demo script.** demo-script.md:45, "`git diff --name-only 0b2ad67 1782097 -- modules tests build.sbt project .scalafmt.conf` listed no files (exit 0)": session statement. Not checkable by me.
  10. **Exit code of run.py all.** evaluation.md:36 repeats REPORT's "exit 0 of `run.py all` as the orchestrator's statement of the human's report". It is sourced to session statement in Phase 16, and REPORT
  already labels it.
  11. **Link checks.** README.md:566-572, final-report.md:284, release-manifest.md:243, and the link-check lines in the other docs say every relative link was checked by hand. This is the documentation-engineer's
  statement, with no link-check output file. I checked a sample of links (below).
  12. **Final-report checksum.** release-manifest.md:195 and final-report.md:280, "computed by the human after commit": not yet recorded (correctly labelled).
  13. **Billing figures.** reports/final-report.md:212-215. The Phase 6, 8, 14 and 15 console figures trace to the gate files, which record what the human reported. They are traceable; I list them only because the
  underlying console readings are not in the repository.

  ## What I did not check
  - I did not recompute any sha256 (section 9, the dataset files, or the plan file), and I did not run git (d68c7db's diff, the git diff in demo-script.md:45, `git ls-files`).
  - I did not check every relative link. I sampled about 40 targets: the spark schema docs, cleanup checklists, operations runbooks, phase-02 files, licenses, the p16 raw and evaluation files, records, Glob of
  reports/, .github and docs/incidents. All exist. Anchor fragments such as `#agent-catalog` were not checked against GitHub's slug rules.
  - docs/runbook.md, docs/service-limits.md and docs/data-lineage.md were checked by heading and spot sections only. architecture.md sections 2-5 and threat-model.md sections 1-7 were not line-checked, and the
  file:line citations inside them are unchecked apart from the ones named above.
  - I did not open the cited line ranges for SPEC lines 1590-1620, 28-41 and 66-80 beyond the start of each range. I did not check the per-line license citations in manifest lines 180-183, 525-528, 968-971 and
  1107-1110; I opened only 805-811.
  - I did not read the README sections on Terraform, deployment, cleanup and experiment usage against the script headers (scripts/*.sh line ranges).
  - I did not read every raw JSON key cited by evaluation.md. I relied on REPORT for those values, except g7-reproducibility.json `clean_checkout_build` and index.json, which I read.
  - The GitHub MCP server was not connected, so I had no PR view.