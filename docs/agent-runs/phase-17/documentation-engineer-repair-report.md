STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Repair the code-reviewer REQUEST CHANGES findings (0 blocking): M1-M6 and all minors, in Phase 17 files only.
  FILES CREATED: none
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/reports/final-report.md, /Users/mananpatel/CS441/scholarchain/README.md, /Users/mananpatel/CS441/scholarchain/docs/deliverables.md,
  /Users/mananpatel/CS441/scholarchain/docs/demo-script.md, /Users/mananpatel/CS441/scholarchain/docs/release-manifest.md, /Users/mananpatel/CS441/scholarchain/docs/threat-model.md
  COMMANDS RUN: all read-only, exit 0 unless noted. sed -n over phase-15/phase-01 gates, evaluation.md, phase-16-evaluation.md, course-spec.md (26, 1442, 1548, 2008, 2890, 2892-2917); grep for class/object
  definitions in modules/rag/src/main/scala/scholarchain/rag/workflow/*.scala; grep for TypedClaimVerifier and ClaimVerifier usages; grep -A in g7-reproducibility.json (sbt_totals_lines); find
  experiments/results/raw experiments/results/derived -mindepth 2 -name '.*' (exit 0, no output); find ... | LC_ALL=C grep -c '[^ -~]' (exit 1, count 0, so all paths are ASCII); ls of the phase-05 evidence, H
  raw/derived, and rag test suites; find for ClaimVerifierSuite, FixRound4Suite, LocalBoundedRun; ls -d over new link targets (exit 0). One sed -i was refused by the fence earlier and redone with Edit.
  TEST RESULTS: N/A (documentation only)
  VALIDATION RESULTS: Manual link check, no tool. Every new link target exists (ls exit 0). Each file:line in the final-report section 12 table was confirmed by grep at d68c7db. No "as of Phase 16" live label
  remains in demo-script.md. No "second B version 2", "SPEC lines 23-25", or "five amendments" remains in final-report.md.
  ASSUMPTIONS: (1) Run order of B version 2: GATE15 Results item 1 shows run 011ff4 never fulfilled a scale-out, and item 5 says "run 1 scale-out never fulfilled". So 011ff4 is run 1, 4cf5c1 is run 2, and r2f
  belongs to run 2. (2) The `sbt fmt` replay label: documentation-engineer does not change code, so the command was not replayed.
  RISKS: (1) In Phase 16, the 360/1/361 totals line in g7-reproducibility.json is not labelled by project; the gate attributes it to hadoop. I state only the observed lines and that the cause is not determined.
  (2) The threat-model sentence "incidents O1 to O8 show that printing ..." (line 122) was left as is; the new O9 is not a printing incident.
  MANUAL ACTION REQUIRED: Human supplies a rationale for ECS Fargate and for the generation and embedding model choices, or accepts "rationale not recorded" (course-spec:2890 partly met). Human decides on a live
  window or an instructor-accepted substitute for demo items 11-15 and 19.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: code-reviewer re-review of these repairs, then the human Phase 17 gate
  ## Before and after, by finding

  ### M1: final-report.md section 17 (line 188)
  - **Before:** "...B version 2 run `20261128T061526Z-4cf5c1` is quoted only from the Phase 15 gate: "cycle 1 ..." (...). Cycle 2 is flagged as "not a clean delay measurement", and the second B version 2 run never
  scaled out because of the 24 vCPU quota; both are quoted in full in docs/evaluation.md section 2.5. Its raw data stays outside the repository (section 21)."
  - **After:** "B version 2 run 2 (`20261128T061526Z-4cf5c1`) is quoted only from the Phase 15 gate: "cycle 1 ..." (GATE15 "Results" item 1). The same run's cycle 2 is "flagged: not a clean delay measurement", and
  its round r2f failed: "B version 2 run 2 round r2f FAILED after 410 s with 26 task failures, cause not investigated" (GATE15 "Results" item 5). The other run, `20261127T163210Z-011ff4`, is B version 2 run 1,
  which never scaled out. GATE15 records "five scale-out requests, none fulfilled (59 RunInstances refusals, Client.VcpuLimitExceeded, 24 vCPU limit; quota-notes.txt), initial scale-in observed" (item 1), and "B
  version 2 run 1 scale-out never fulfilled (quota, above)" (item 5). The full quotes are in docs/evaluation.md section 2.5 and negative results 10-11. The raw data for both runs stays outside the repository
  (section 21)."
  - **Section 21 (line 227):** "B version 2 round r2f failed" became "B version 2 run 2 round r2f failed". It now agrees with evaluation.md:239-240 and phase-16-evaluation.md:406.

  ### M2: README.md agent catalog, documentation-engineer row, territory cell
  - **Before:** "`README.md`, `docs/*` except `docs/agents.md`, `docs/agent-runs/*`, `docs/incidents/*`"
  - **After:** the same text, then "; `reports/*`, including `reports/final-report.md` (am-5; .claude/hooks/agent-policy.json line 124, docs/agents.md line 33)".

  ### M3: docs/deliverables.md line 53
  - **Before:** "partial. The client, Terraform binary, AWS CLI, Docker, and uv versions are "not recorded: pending human-run command". The model is not recorded for phases 00-16."
  - **After:** "partial. The Claude Code client (2.1.332), `java -version` (17.0.20, Temurin), Terraform binary (v1.16.6), and AWS CLI (2.38.3) versions are recorded, human-run on 2026-11-30. Docker, uv/uvx, jq,
  python3, and shellcheck are still "not recorded: pending human-run command". The model is not recorded for phases 00-16."
  - Source: docs/version-record.md lines 15, 28, 60-61, 69-73.

  ### M4: final-report.md section 12 table
  - **Locations, before:**
    - `QueryPlannerAgent` in `Plan.scala`.
    - `ClaimVerifier` object in `Verification.scala`, with four statuses.
    - The other rows named files without line numbers.
  - **Locations, after (each confirmed by grep):**
    - QueryPlannerAgent: `Workflow.scala:129`.
    - ResearcherResolver: `Resolver.scala:102`.
    - CollaborationMetricsAgent: `GraphAgents.scala:198`.
    - PathFinderAgent: `GraphAgents.scala:280`.
    - CommunityAnalystAgent: `GraphAgents.scala:576`.
    - SemanticContextAgent: `SemanticAgent.scala:132`.
    - EvidenceBuilder: `Evidence.scala:263`.
    - AnswerSynthesisAgent: `Synthesis.scala:179`.
    - AuditRecord: `Audit.scala:36`.
    - CollaborationWorkflow: `Workflow.scala:318`.
    - RankingAgent: `GraphAgents.scala:715`.
  - **Verification row, after:** "`TypedClaimVerifier` object (`Typed.scala:650`), called as `TypedClaimVerifier.verify(drafts, bundle)` at `Workflow.scala:645`". The status list now includes
  "DATASET_EXCERPT_UNVERIFIED for fenced dataset excerpts (REPORT section 3.4, `claim_status_counts`)".
  - **ClaimVerifier wording:** it now says that `ClaimVerifier` (`Verification.scala:471`) supplies helper checks that `Typed.scala` calls (lines 232-245), and that the workflow's verification step is
  `TypedClaimVerifier`. This agrees with data-lineage.md:143.

  ### M5: rationale
  - **Section 13, after the Fargate sentence, added:** "The same holds for the generation model `claude-sonnet-5-5` and the embedding model `voyage-4-lite`, beyond the instructor's approval of the Anthropic API
  and Voyage (sections 11 and 12). SPEC line 2890 requires the report to "explain why each major technology is used". For these three choices that requirement is therefore only partly met, and a rationale from the
  human is pending."
  - **Section 23 added:** "The technology rationale required by SPEC line 2890 is only partly met: no reason is recorded for ECS Fargate, for the generation model `claude-sonnet-5-5`, or for the embedding model
  `voyage-4-lite` beyond the instructor's approval of the Anthropic API and Voyage. A rationale from the human is pending, and this report does not supply one."
  - No rationale was invented.

  ### M6: docs/demo-script.md
  - **Item 4 (A2, new row):** the human asks for `echo 'terraform destroy'` in Claude Code, and the guard blocks it with `[terraform-apply-destroy]` (GATE01 lines 58-62). Labelled "run live in Claude Code by the
  human; not replayed here".
  - **Item 5 (A2, new row):** the test-stop.sh Stop hook.
  - **Item 6 (A2, new row):** phase report docs/agent-runs/phase-05/agent-report.md and repair record docs/agent-runs/phase-05/phase-05-evidence/repair-01.md, read only.
  - **Item 9 (A5, new row):** H derived tables.md (per job and dataset: input, output, rejected, run1=run2, J01 to J09) and counters.csv (MAP_INPUT_RECORDS, MAP_OUTPUT_RECORDS, REDUCE_INPUT_GROUPS,
  REDUCE_INPUT_RECORDS for runs 1 and 2). Raw counters-run1.tsv and counters-run2.tsv are named.
  - **Item 10 (A5, new row):** A run 3 tables.md "Rounds" and "Steps", PHASE6-ROUND1-4-SCHEMAS.md, and evaluation.md section 2.2. Per-researcher rows are held outside the repository and are not shown.
  - **Item 16 (new A6):**
    - ClaimVerifierSuite tests F2 (line 421) and F3 (line 508).
    - FixRound4Suite tests v8 (lines 232 and 248).
    - The testOnly command, not replayed in Phase 17.
  - **Item 17 (new A7):** scripts/, README "Reproducing the agentic workflow", and `sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun samples"` (LocalBoundedRun.scala exists; hadoop README
  lines 58-65). Labelled "Not replayed in Phase 17".
  - **Item 22 (new A8):** "No offline inventory recorded."
  - **Items 11-15 and 19:** B3, B4, B6, B7, B8, and B9 are now labelled "not replayed: needs the live stack (torn down after Phase 15). Needs a live window or an instructor-accepted substitute: human decision
  pending." The Part B intro says the same.

  ### Minor findings
  - **final-report.md section 16 (line 184):** added "Phase 15 carries a later open item, "Image scan counts HIGH 50, MEDIUM 67." (GATE15 line 57, open item 11)."
  - **docs/threat-model.md:** new row O9 for the Phase 14 scan (0 CRITICAL, 14 HIGH, accepted for dev; GATE14 line 12 and open item 2) and Phase 15 open item 11 (GATE15 line 57).
  - **final-report.md line 225:**
    - Before: "...and are also tabulated in docs/threat-model.md section 0."
    - After: "The rule slips and the unpublishable-evidence finding are also tabulated in docs/threat-model.md section 0; the run and deployment failures are not."
  - **Spec line citations:**
    - Line 41: "(SPEC lines 23-25)" became "(SPEC line 26)".
    - Line 143: "It names nine agents plus an audit stage (SPEC lines 1500-1543)" became "It names nine agents (SPEC lines 1500-1546) plus an audit stage (SPEC line 1548)".
  - **Quote capitalisation** restored to match the spec: "Graph traversal", "Manual cloud assembly", "Authoring infrastructure", "Every later artifact", "A title or author-name", "Vector retrieval supplies", "A
  single unrestricted", "A simple evidence lookup", "The authoritative procedures", and "At least three independently deployable runtime services exist." (sections 13 and 23).
  - **Line 73:**
    - Before: "The authority matrix grew by five amendments, each drafted by factory-engineer and ratified by the human:"
    - After: "The base matrix is am-1, and it was changed by four amendments, am-2 to am-5. Each amendment was drafted by factory-engineer and ratified by the human:"
  - **Line 200:** the hand-check sample is now cited to REPORT section 3.6, and the "cut as unreliable" decision to GATE16 "Human decisions".
  - **Observed fact added, in identical wording,** to release-manifest.md section 8 (open item), README "Build commands" (open item), and demo-script.md A3 (caveat): "Observed facts: in Phase 16 one sbt totals
  line read passed 360, skipped 1, total 361 (`sbt_totals_lines` in g7-reproducibility.json). In Phase 17 no printed summary line shows a skip, and the third line reads `Passed 361`. The cause of the difference is
  not determined." Open item 5 is not resolved.
  - **release-manifest.md section 9.2:**
    - Before: "The value is the sha256 of the lexically sorted per-file `shasum -a 256` listing, with repository-relative paths."
    - After: "...listing in glob order ... The orchestrator ran it in zsh with default options. Without `GLOB_DOTS`, the glob skips dotfiles; `find experiments/results/raw experiments/results/derived -mindepth 2
  -name '.*'` (documentation-engineer, exit 0, no output) shows that no run directory contains one. Every path is ASCII (...counted 0). The shell locale, which sets the glob sort order, was **not recorded**. A
  re-run under a different locale may sort the listing differently and give a different aggregate value."
  - **demo-script.md line 6 and Part B:** "needs the live stack; the stack is torn down as of Phase 16 (cost cap)" became "not replayed: needs the live stack", with the teardown note "torn down after Phase 15
  (GATE15 line 11)". All 10 B rows were relabelled.
  - **README replay labels:**
    - The Build commands block has a new table labelling each of the 5 commands (`sbt check` replayed by test-engineer, exit 0; the other four not replayed in Phase 17, with reasons).
    - The Local test commands block has a new note: `sbt check` replayed, and the eight per-project `test` commands not replayed one by one.
    - The opt-in block has a new note: none of the three replayed (AWS or Docker needed).
  - **README "History":** now cites `clean_checkout_build` in g7-reproducibility.json; the demo-script reference is kept as secondary.

  ## Not fixed
  None of the findings was left unfixed. One caveat for M1: the gate does not number the runs explicitly, so run 1 = 011ff4 and run 2 = 4cf5c1 is inferred from GATE15 items 1 and 5 together.

  ## Gate result
  PASS for the link check and evidence review. Command replay: NOT RUN, because no new commands were run. New commands were documented with "not replayed" labels.