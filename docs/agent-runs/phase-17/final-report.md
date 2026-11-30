 **Plan as approved (orchestrator)**
  - Step 1: documentation-engineer writes every document except the final report, in three parallel batches with no shared files.
    - Batch A: README.md, docs/deliverables.md, docs/version-record.md.
    - Batch B: docs/architecture.md, data-lineage.md, api.md, service-limits.md, threat-model.md.
    - Batch C: docs/evaluation.md, runbook.md, demo-script.md.
  - Step 2: test-engineer runs `sbt check` once. Its counts feed the README and the release manifest.
  - Step 3: documentation-engineer writes docs/release-manifest.md.
  - The final report is written last, at reports/final-report.md once am-5 is ratified (otherwise at docs/report/final-report.md).
  - Step 4: a final read-only review by code-reviewer, which must list every claim it cannot trace to a file. Fixes are routed back, with one re-review.
  - Blockers raised at planning:
    1. reports/ had no owner.
    2. documentation-engineer's Bash allowlist covers only sbt, and lychee, markdown-link-check and mmdc are not installed.
    3. Artifact checksums.

  **Human decisions on approval**
  1. reports/: option (b). factory-engineer drafts am-5 (agent-policy.json, and docs/agents.md sections 2 and 2.1) and stops; nothing takes effect before ratification.
  2. The docs state "manual link check, no tool" and "diagrams are Mermaid source, not rendered".
  3. Checksums: `shasum -a 256`, read-only, by the orchestrator, over the frozen result files, the p16 and E manifests, records/ and experiments/results. The exact command is recorded, and the data root is never
  touched.
  4. docs/evaluation.md carries all 10 Phase 16 open items. sbt check runs once. Time box about 2.5 h after the amendment.
  5. Additions from the course spec:
     - the README agent catalog (course-spec.md:818);
     - the "Reproducing the agentic workflow" subsection (:820-833).
     The orchestrator also added:
     - docs/version-record.md (:816);
     - the submission checklist and the layout map in docs/deliverables.md;
     - the validate-agents.sh command, labelled human-run.

  **Amendment am-5**
  - factory-engineer drafted the amendment as diffs only, writing no files.
  - On request, the orchestrator wrote it as a single patch in the scratchpad (am-5.patch) in the order P, A1, A2, A3, A4, C, V, with the validator hunk line numbers corrected to the current file (427 and 1248).
  - `git apply --check` was refused for the orchestrator. The human applied the patch and committed it as d68c7db.
  - The session's documentation-engineer definition predates am-5, so the final-report work order named reports/final-report.md explicitly.

  **Steps**
  - Batches A, B and C completed.
  - test-engineer ran the single sbt check while batch B was finishing. That was a deviation in timing; see Deviations.
  - Step 3 filled the test counts, the human-run versions and the release manifest.
  - Two follow-ups aligned the generation model ID: architecture.md:212, and manifest section 7.
  - The final report was written at reports/final-report.md. Mid-run, the human corrected its structure to the 25 sections of course-spec.md:2860-2890.
  - deliverables.md PENDING-STEP-2 was fixed.

  **Resolution of review findings**
  - Round 1 (REQUEST CHANGES). The repair round fixed everything:
    - M1: the B version 2 run numbering.
    - M2: the catalog row was missing reports/*.
    - M3: deliverables.md:53 was stale.
    - M4: the section 12 code locations.
    - M5: the rationale is stated as "partly met".
    - M6: demo coverage gaps.
    - All 10 minor findings.
  - Confirmation: APPROVE WITH NITS (N1-N3).
  - N1-N3 were fixed. Section 26 "Technology choices" was added, using repository records only, then the author's rationale on human instruction. Lines 5, 138, 159, 167, 248 and 315 were aligned with it.
  - Final pass on that scope: APPROVE WITH NITS. F1 and F2 are open.

  **Rule slips (kept, not edited out)**
  - None of the recorded kind: no identifier or raw row was printed or written, as far as the orchestrator observed.
  - Near-miss: in step 3, documentation-engineer read field values from D1 raw results.jsonl. Its report says only the field values (model and prompt version labels) were extracted.
  - The orchestrator mis-briefed step 3: it said docs/service-limits.md held the "not recorded" model statement, when it was docs/architecture.md:212. The agent caught it, and the fix was routed.

  **Failures**
  - M1 was a factual error in the first final-report draft. It contradicted the Phase 15 gate and the report's own line 227.
  - The first final-report brief used the 11 Phase 17 work-order headings, not the 25 sections of course-spec.md:2860-2890. The human caught this and the report was restructured.
  - Fence and guard refusals (listed in agent-report.md). None was worked around by assembling strings; each was rerun in an allowed form or dropped.
  - The orchestrator could not:
    - write a per-file checksum list (no write territory for redirects);
    - run version commands or `locale`;
    - run `git apply --check`.

  **Deviations**
  - Checksums are per run directory (an aggregate of the sorted per-file listing), not per file, because the orchestrator cannot write a listing file. The method and its locale limit are stated in
  docs/release-manifest.md section 9.
  - sbt check ran before batch B finished and before the final report existed. The tree changes after it are Markdown only, which sbt does not read. The manifest says sbt check ran on 1782097, not on d68c7db.
  - The orchestrator added course-spec items beyond the work order: version-record, the submission checklist, the layout map, and later the demo-requirements coverage. The human approved these.
  - Section 26 "Technology choices" was added beyond the 25 required sections. The spec says "at least".

  **Limits carried into the docs**
  - All 10 Phase 16 open items.
  - B version 2 is quoted from the Phase 15 gate only.
  - Live steps are "not replayed: needs the live stack" (torn down after Phase 15).
  - OpenSearch is not implemented, there is no real LLM adjudication, and answer mode on the 37 questions never ran.
  - There is one ECS service, against course-spec.md:2830, with no deviation record.
  - Rationale is not recorded for uPickle and MUnit, for claude-sonnet-5-5 beyond the instructor's approval, or for Region us-east-2 beyond "human decision". Other rationale in section 26 is partly "Author's
  decision, Phase 17", not a repository record.

  **Human actions**
  1. Review and commit the Phase 17 docs (13 files). Then run `shasum -a 256 reports/final-report.md` and record the value.
  2. Save docs/agent-runs/phase-17/ (prompt.md, this agent-report.md, final-report.md, the subagent report files, human-gate.md, commit.txt).
  3. Replace TODO_EMAIL.
  4. Confirm that the "Author's decision, Phase 17" statements in section 26 are your own words.
  5. Decide F1 and F2 (wording nits in section 26), if wanted.
  6. Decide on a live window or an instructor-accepted substitute for demo items 11-15 and 19.
  7. Optionally archive the scratchpad check.log, and run the remaining version commands (docker, uv, uvx, jq, python3, shellcheck).
  8. Decide what .gitleaks.toml is and who owns it.

  **Open items**
  1. F1 (final-report.md:248): "every major technology except" overstates the case. For Hadoop, EMR and Spark the author's reason is the course requirement; line 308 says "most".
  2. F2 (final-report.md:301, 304): the author's-decision cells for claude-sonnet-5-5 and the Region restate the record. Suggested wording: "none beyond the record".
  3. The Phase 17 sbt check log is not archived in the repository.
  4. The checksum locale was not recorded.
  5. The final-report checksum is not yet recorded.
  6. There is no deviation record for the single ECS service (course-spec.md:2830).
  7. Demo items 11-15 and 19 can be shown only live.
  8. Routing items raised by agents, not routed in Phase 17:
     - The rollback.sh --previous wording conflicts with the Phase 14 release record (infra-engineer).
     - infra/scripts/diagnose/ is empty although incident-responder's allowlist names it (infra-engineer).
     - docs/agents.md section 7 says uv is "not currently installed" (factory-engineer).
     - Whether a CloudTrail trail exists (infra-engineer).
     - Neptune and DynamoDB load run IDs for lineage (experiment-engineer or the human).
  9. The docs/agent-runs/** ownership gap is still unratified (docs/agents.md section 2.2).
  10. Phases 04b and 04c have no commit.txt, and phases 00 and 04c have no agent-report.md (the human's record).
  11. phase-16-evaluation.md section 1 still says docs/agent-runs/phase-16/ does not exist (Phase 16 open item 10).
  12. .gitleaks.toml is untracked at the root, with unknown origin and no owner.
  13. The Phase 16 open items are carried unchanged (docs/evaluation.md section 7).

  **Report files**
  Each file holds the verbatim subagent report, unchanged:

  | File | Contents |
  | --- | --- |
  | factory-engineer-report.md | am-5 draft, diffs only |
  | documentation-engineer-batch-a-report.md | README, deliverables, version-record |
  | documentation-engineer-batch-b-report.md | architecture, data-lineage, api, service-limits, threat-model |
  | documentation-engineer-batch-c-report.md | evaluation, runbook, demo-script |
  | test-engineer-report.md | single sbt check |
  | documentation-engineer-step-3-report.md | test counts, versions, release manifest |
  | documentation-engineer-step-3-followup-1-report.md | architecture.md:212 |
  | documentation-engineer-step-3-followup-2-report.md | manifest section 7 |
  | documentation-engineer-final-report-report.md | final report (25 sections), manifest am-5 update, links |
  | documentation-engineer-deliverables-fix-report.md | PENDING-STEP-2 in deliverables.md |
  | code-reviewer-report.md | final review, REQUEST CHANGES |
  | documentation-engineer-repair-report.md | M1-M6 and minors |
  | code-reviewer-confirmation-report.md | confirmation, APPROVE WITH NITS |
  | documentation-engineer-nits-section-26-report.md | N1-N3, section 26 |
  | documentation-engineer-author-rationale-report.md | author's rationale in section 26 |
  | documentation-engineer-alignment-report.md | lines 5, 138, 159, 167, 248, 315 |
  | code-reviewer-section-26-report.md | pass on section 26, nits, alignment, APPROVE WITH NITS |