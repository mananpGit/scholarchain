STATUS: COMPLETE
  OWNER: code-reviewer
  WORK ORDER: Phase 17 confirmation pass, read-only. I re-checked M1-M6 and every minor finding from the first review against the repaired files (reports/final-report.md, README.md, docs/deliverables.md,
  docs/demo-script.md, docs/release-manifest.md, docs/threat-model.md). I verified M1 against GATE15, checked every new file:line in M4 and every new demo-script path, and re-scanned for untraceable claims and
  identifiers.
  FILES CREATED: none
  FILES MODIFIED: none
  COMMANDS RUN: none (no shell; Read, Grep and Glob only)
  TEST RESULTS: tests not verified by reviewer. The Phase 17 sbt check output is still in no repository file.
  VALIDATION RESULTS:
  - All 6 major findings are fixed in the text. M5 and part of M6 still wait on human decisions (see Escalations).
  - All 10 minor findings are fixed.
  - I checked 14 new file:line references and 11 new paths; all resolve and match what the docs say about them.
  - The identifier pattern scan of the 13 Phase 17 files found 0 matches.
  ASSUMPTIONS: No other file changed since the first review apart from the six named by the coordinator. I did not diff them; I re-read the changed sections.
  RISKS: Three nits remain (N1-N3), none blocking. Course-spec items 11-15 and 19 still cannot be demonstrated offline, and the technology rationale required by course-spec.md:2890 is still pending from the human.
  MANUAL ACTION REQUIRED:
  - The human supplies the rationale for ECS Fargate, claude-sonnet-5-5 and voyage-4-lite, or accepts the "partly met" statement.
  - The human decides between a live window and an instructor-accepted substitute for demo items 11-15 and 19.
  - The human fills TODO_EMAIL.
  BLOCKED-ON OWNER: none (the nits are optional and would go to documentation-engineer)
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: human gate, then the commit; the human then computes the final-report checksum.

  ## 1. Scope reviewed
  I re-read the repaired sections of six files:
  - reports/final-report.md sections 1-23 in full.
  - README.md lines 155-161, 205-208, 226, 236 and 484.
  - docs/deliverables.md lines 50-55.
  - docs/demo-script.md in full.
  - docs/release-manifest.md lines 174-203.
  - docs/threat-model.md O9 (line 26).

  ## 2. Verdict
  APPROVE WITH NITS.
  
  ## 3. Per-finding verdicts

  **M1: FIXED.**
  - reports/final-report.md:188 now names run 2 (`...4cf5c1`) as the clean cycle-1 run with the r2f failure, and run 1 (`...011ff4`) as the run that never scaled out. Both are verbatim quotes from GATE15 items 1
  and 5.
  - Line 227 agrees ("run 1 never scaled out ... run 2 round r2f").
  - I checked the numbering independently in docs/agent-runs/phase-15/human-gate.md:
    - Line 21 attaches the quota failure (five unfulfilled requests, 24 vCPU limit) to run `...011ff4`.
    - Line 25 says "B version 2 run 1 scale-out never fulfilled (quota, above)" and "B version 2 run 2 round r2f FAILED".
    - Line 24 says the quota "blocked B version 2 run 1" on 2026-11-27, which matches the date in `...011ff4`.
    - So run 1 = `...011ff4`. Run 2 = `...4cf5c1` follows by elimination, and its 11-28 date fits.
  - The numbering now agrees with phase-16-evaluation.md:406-407 and evaluation.md:239-240.
  - See nit N1.

  **M2: FIXED.**
  - README.md:484 lists `reports/*`, including reports/final-report.md (am-5).
  - It cites agent-policy.json line 124 and docs/agents.md line 33; I confirmed both lines.

  **M3: FIXED.**
  - deliverables.md:53 now lists the Claude Code client 2.1.332, Java 17.0.20, Terraform v1.16.6 and AWS CLI 2.38.3 as recorded, and Docker, uv/uvx, jq, python3 and shellcheck as pending.
  - This is consistent with version-record.md:15, 28, 61, 62 and 69-73.

  **M4: FIXED.** Every new file:line in final-report.md:147-158 checks out:
  - `QueryPlannerAgent` is at Workflow.scala:129.
  - `ResearcherResolver` is at Resolver.scala:102.
  - GraphAgents.scala has CollaborationMetricsAgent at :198, PathFinderAgent at :280, CommunityAnalystAgent at :576 and RankingAgent at :715.
  - `SemanticContextAgent` is at SemanticAgent.scala:132.
  - `EvidenceBuilder` is at Evidence.scala:263.
  - `AnswerSynthesisAgent` is at Synthesis.scala:179.
  - `TypedClaimVerifier` is at Typed.scala:650, and the `TypedClaimVerifier.verify(drafts, bundle)` call is at Workflow.scala:645.
  - `ClaimVerifier` is at Verification.scala:471, and its helpers are called at Typed.scala:232-245.
  - `AuditRecord` is at Audit.scala:36, and `CollaborationWorkflow` is at Workflow.scala:318.
  - DATASET_EXCERPT_UNVERIFIED and PARTIALLY_SUPPORTED both exist in Verification.scala (lines 58-59 for PARTIALLY_SUPPORTED).
  - "Nine agents (SPEC lines 1500-1546) plus an audit stage (SPEC line 1548)" matches course-spec.md:1501-1548.

  **M5: FIXED as documentation; the requirement is still open for the human.**
  - final-report.md:166 and :247 now state that course-spec.md:2890 is "only partly met" for ECS Fargate, claude-sonnet-5-5 and voyage-4-lite, and that a human rationale is pending.
  - The report invents no rationale.

  **M6: FIXED; items 11-15 and 19 remain a human decision.** Each new demo-script.md reference resolves:
  - **Item 4** (line 39): it cites GATE01:58-62, and I confirmed the block text there.
  - **Item 5** (line 40): test-stop.sh.
  - **Item 6** (line 41): docs/agent-runs/phase-05/agent-report.md exists, and the quoted title of repair-01.md matches its line 1.
  - **Item 10** (line 74): the A run-3 tables.md has the "Rounds" label at line 3 and "Steps" at line 13. The `output_records_tables` column is at line 5, and round rows show COMPLETE. The PHASE6-ROUND1 to ROUND4
  schema files exist.
  - **Item 9** (line 76): the H derived tables.md and counters.csv exist. The four named counters appear in counters.csv (96 matching lines). The raw files counters-run1.tsv and counters-run2.tsv exist.
  J01-DblpExtract and J09-GraphCandidateExport appear in tables.md.
  - **Item 16** (lines 84-85): ClaimVerifierSuite.scala has the quoted test names at :421 and :508. FixRound4Suite.scala has them at :232 and :248.
  - **Item 17** (lines 90-92): LocalBoundedRun.scala exists at the cited path, and hadoop README.md:58-65 holds the command.
  - **Item 22** (line 96): A8 states plainly that no inventory is recorded.
  - **Items 11-15 and 19**: B3, B4 and B6-B9 (lines 106-112) carry "human decision pending".

  **Minor findings:**
  - **Security scans: FIXED.** final-report.md:184 quotes GATE15:57 (open item 11, "HIGH 50, MEDIUM 67"). threat-model.md:26 (O9) cites GATE14 line 12 and open item 2, and GATE15 line 57; I confirmed all three.
  - **Threat-model section 0 description: FIXED.** final-report.md:225 now says the rule slips and the unpublishable-evidence finding are tabulated there, and the run and deployment failures are not.
  - **SPEC line numbers: FIXED.** The central question is now cited at line 26 (final-report.md:41), and the agents at 1500-1546 plus 1548 (:143).
  - **Quote capitalisation: FIXED.** I grepped every quote against the spec text: :67/896, :113/1208, :130 and :137/1442, :143/1492, :164/1584, :170/1756, :176/1881, :178/1964, and :166 and :247/2830. All match.
  - **Amendment count: FIXED.** final-report.md:73 now reads "base matrix am-1 ... four amendments, am-2 to am-5".
  - **REPORT 3.6 citation: FIXED.** final-report.md:200 now cites REPORT section 3.6 for the hand-check sample and GATE16 only for the cuts.
  - **360/1/361 observed facts: FIXED.** release-manifest.md:176, README.md:207 and demo-script.md:47 now state the observed difference. Each cites g7-reproducibility.json `sbt_totals_lines`, which I confirmed in
  the first pass.
  - **Checksum method: FIXED.** release-manifest.md:203 states zsh with default options, that dotfiles are skipped (with a check that none exist), that paths are ASCII, and that the locale is "not recorded" and
  may change the result.
  - **Torn-down labels: FIXED.** demo-script.md:6, :100 and :104-113 now say "not replayed: needs the live stack (torn down after Phase 15)", citing GATE15 line 11.
  - **Per-command replay labels: FIXED.** README.md:157-161 is a per-command table. Lines 226 and 236 carry replay-status sentences, and line 208 now cites g7-reproducibility.json for the Phase 16 history.

  ## 4. Remaining nits (optional, documentation-engineer)
  - **N1.** final-report.md:188 says run 2 is `...4cf5c1` without saying this is inferred by elimination: GATE15 never writes "run 2" next to that run ID. Adding "(inferred from GATE15 items 1 and 5 and line 24)"
  would make the inference explicit.
  - **N2.** demo-script.md:74 says "round-1 to round-4 COMPLETE", while final-report.md:123 says A run 3 "completed all five rounds" (round-2-flagged is the fifth). Not a contradiction, but the wording differs.
  - **N3.** demo-script.md:86 says "Both suites ran inside the Phase 17 sbt check". That is inferred from `markTestRun` running all Test suites, plus the unarchived session run; it is listed below.

  ## 5. Ownership and boundary audit
  - No new paths were added; all repairs are inside documentation-engineer's territory.
  - Nothing new appears under docs/agent-runs (a Glob for phase-17 found nothing).
  - No module-boundary or ownership misdescription remains. M2 is closed.

  ## 6. Escalations for a human
  - **E1 (open).** Demo items 11-15 and 19 need a live window or an instructor-accepted substitute.
  - **E2 (open).** The rationale for ECS Fargate and the two model choices is still pending.
  - **E3 (closed in docs).** The Phase 15 HIGH 50 image-scan figure is now stated in the final report and the threat model. Whether to act on it is the human's call.
  - No secrets, account IDs, bucket names, hosts or raw rows were found.

  ## Claims not traceable to a file (updated)
  Items 1-13 from the first list still stand unchanged:
  1. The Phase 17 sbt check details.
  2. The orchestrator's sum of 2494.
  3. HEAD at step 3.
  4. The d68c7db file list from `git show --stat`.
  5. The section 9 checksums, the 526-file count, and the glob-equals-find check.
  6. The human-run toolchain versions. These are now also in deliverables.md:53.
  7. The Phase 17 model, claude-opus-5-5.
  8. The documentation-engineer's `sbt --version`, `sbt projects`, `which` and `jq` outputs.
  9. The `git diff --name-only 0b2ad67 1782097` result in demo-script.md:48 (was :45).
  10. The exit code of `run.py all`.
  11. The manual link checks.
  12. The final-report checksum, still pending.
  13. The console billing readings, which are traceable to the gates.

  Except for items 12 and 13, these are sourced to session statements with no repository file.

  Additions since the first list:
  14. **[NEW] Dotfile and ASCII checks.** release-manifest.md:203 says `find experiments/results/raw experiments/results/derived -mindepth 2 -name '.*'` gave no output, and `LC_ALL=C grep -c '[^ -~]'` counted 0,
  both run by documentation-engineer. Session statement, no repository file. My Glob found only experiments/results/raw/.gitkeep at depth 1, which is consistent.
  15. **[NEW] Shell options.** release-manifest.md:203 says "The orchestrator ran it in zsh with default options". Session statement, no repository file.
  16. **[NEW] Suites inside the Phase 17 run.** demo-script.md:86 says ClaimVerifierSuite and FixRound4Suite "ran inside the Phase 17 sbt check". This is an inference from `markTestRun` (build.sbt:555-557) plus
  the unarchived run in item 1. Session statement, no repository file.
  17. **[NEW] Grep at d68c7db.** final-report.md:158 says "All lines were checked with grep on the repository at d68c7db". This is the documentation-engineer's statement, but I independently verified every line it
  lists, so the content is now traceable.

  ## What I did not check
  - I did not diff the repaired files against their earlier versions. I re-read only the sections named in the coordinator's list, plus all of the final report through section 23 and all of the demo script.
  - I did not re-check unchanged docs: evaluation.md, api.md, architecture.md, data-lineage.md, runbook.md, service-limits.md and version-record.md.
  - I recomputed no checksums and ran no git command.
  - I did not check anchor links against slug rules.