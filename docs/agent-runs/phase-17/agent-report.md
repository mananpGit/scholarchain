STATUS: COMPLETE
  OWNER: orchestrator (main session; routes work, authors no repository artifacts)
  WORK ORDER: Phase 17. Produce the complete ScholarChain documentation from verified repository state and archived experiment evidence (docs/course/course-spec.md:2145-2175), then a final read-only review by
  code-reviewer, a final test run by test-engineer, and a release manifest.
  - Human clarifications applied:
    - Plan first, then stop for approval. No commits by agents.
    - Offline only: no AWS, credentials, network or new experiments. Live-only steps are written as "not replayed: needs the live stack", and missing facts as "not recorded".
    - Sources: the Phase 15 and 16 records, experiments/results, and docs/report/evaluation/phase-16-evaluation.md, which is summarised and linked, not contradicted, with its limits carried. The untracked drafts
  in ~/CS441/scholarchain-16-17 supply structure only. B version 2 is cited only as quoted in the Phase 15 gate.
    - Paths: reports/final-report.md, docs/api.md, docs/release-manifest.md. The README uses student name Manan Patel and the literal TODO_EMAIL.
    - Never print or write account IDs, bucket names, hostnames, key material or raw data rows. Nothing is written under docs/agent-runs. docs/agents.md is not edited, and other worktrees are not touched.
    - code-reviewer lists every claim it cannot trace to a file.
    - Later human decisions: am-5 option (b); checksums by the orchestrator with shasum -a 256; all 10 Phase 16 open items carried; sbt check run once; the course-spec README additions (agent catalog, reproduction
  subsection); the final report follows the 25 sections of course-spec.md:2860-2890; nits N1-N3 fixed; a "Technology choices" section added; the author's rationale added; earlier lines aligned to section 26.

  FILES CREATED: none in the repository by the orchestrator. One scratch file was written: <scratchpad>/am-5.patch (the amendment as a single unified patch, applied by the human). Proposed files under
  docs/agent-runs/phase-17/, which the human saves from chat text: agent-report.md, final-report.md, and the 17 subagent report files listed in final-report.md "Report files". Created by agents, uncommitted at the
  time of writing:
  - README.md
  - docs/api.md, architecture.md, data-lineage.md, deliverables.md, demo-script.md, evaluation.md, release-manifest.md, runbook.md, service-limits.md, threat-model.md, version-record.md
  - reports/final-report.md
  FILES MODIFIED: none by the orchestrator. The am-5 constitutional change (agent-policy.json, docs/agents.md, .claude/agents/documentation-engineer.md, validate-agents.sh) was applied and committed by the human
  as d68c7db, from the factory-engineer draft.

  COMMANDS RUN (orchestrator; read-only unless noted, exit 0 unless noted):
  - Survey:
    - git rev-parse HEAD gave 1782097130f48f2e62c8cb276963dd446c3c1564.
    - ls of the repository root, docs, docs/report, records, experiments and experiments/results.
    - grep of agent-policy.json for reports/ (no match) and for the documentation-engineer entry.
    - ls of docs/demo, docs/diagrams, docs/operations, records/*, experiments/{manifests,results/*}, infra/scripts/*, scripts and modules.
    - git ls-files docs/agent-runs (phase-15/16 entries).
    - which lychee markdown-link-check mmdc shasum: only shasum is present, and the exit code was non-zero.
    - grep of build.sbt for check and addCommandAlias.
    - ls of the derived run folders.
    - wc of the Phase 16 evaluation report, the gates and the release record.
    - ls of ~/CS441/scholarchain-16-17/{docs,reports,README.md}; reports/ is absent there.
    - sed of the phase-16 human gate (all 41 lines).
    - grep of the release record for digest, checksum and plan.
    - sed of course-spec.md:725-835, 2145-2180 and 2860-2899.
    - Read of the phase-16 agent-report.md and final-report.md, for this format.
  - Toolchain: cat project/build.properties; grep project/Versions.scala for scala.
  - Checksums: find experiments/results records -type f | wc -l gave 533. Then:
    - `shasum -a 256` of experiments/manifests/p16-offline-eval.json, e-retrieval-modes-dev.json and the 4 records files.
    - `shasum -a 256 <run-dir>/**/* 2>/dev/null | shasum -a 256` for each of the 30 raw and derived run directories, in zsh with default options from the repository root.
    - `shasum -a 256 experiments/results/raw/*/*/**/* experiments/results/derived/*/*/**/* 2>/dev/null | wc -l` gave 526, which equals the find count.
    - find of dotfiles: only 3 empty .gitkeep files, none in a run directory.
  - Patch: Write of <scratchpad>/am-5.patch; sed and grep of the hunk context lines in agent-policy.json, docs/agents.md, documentation-engineer.md and validate-agents.sh.
  - Checks:
    - git status --short and git log --oneline -3 (several times); git show --stat HEAD for d68c7db.
    - grep agent-policy.json for "reports/*".
    - Identifier scans of the Phase 17 files (12-digit numbers, amazonaws.com, ARNs with account numbers, e-mail addresses, s3:// names, URLs): no matches, exit 1 for grep.
    - grep of final-report.md headings, and its "rationale not recorded" lines.
    - sed of phase-14 gate line 13, architecture.md:212, phase-15 gate line 24, runtime variables.tf:225, runtime README lines 17, 48 and 54, STORAGE-DESIGN.md:683-690, storage/variables.tf:2 and
  docs/agents.md:137.
    - ls, wc and head of .gitleaks.toml.
  - Refused by the agent fence or the guard; nothing ran in any of these cases:
    - git -C <worktree> status
    - a recursive grep under infra/terraform (guard secret-read)
    - awk
    - claude --version, java -version and terraform version
    - output redirection to the scratchpad
    - xargs
    - a zsh glob qualifier `(.)`, read as substitution
    - a for loop with $(...)
    - git apply --check
    - locale
  - Agent invocations:
    1. factory-engineer: am-5 draft, diff only, no writes.
    2. documentation-engineer: batch A (README, deliverables, version-record).
    3. documentation-engineer: batch B (architecture, data-lineage, api, service-limits, threat-model).
    4. documentation-engineer: batch C (evaluation, runbook, demo-script).
    5. test-engineer: the single sbt check.
    6. documentation-engineer: step 3 (test counts, versions, release manifest).
    7. documentation-engineer: follow-up 1 (architecture.md:212).
    8. documentation-engineer: follow-up 2 (manifest section 7).
    9. documentation-engineer: final report and manifest update, restructured mid-run to the 25 spec sections.
    10. documentation-engineer: the PENDING-STEP-2 fix in deliverables.md.
    11. code-reviewer: final review, REQUEST CHANGES.
    12. documentation-engineer: repair of M1-M6 and the minors.
    13. code-reviewer: confirmation, APPROVE WITH NITS.
    14. documentation-engineer: nits N1-N3 and section 26.
    15. documentation-engineer: the author's rationale in section 26.
    16. documentation-engineer: alignment of lines 5, 138, 159, 167 and 248.
    17. code-reviewer: pass on section 26, the nits and the alignment, APPROVE WITH NITS.
  - Run by the human:
    - claude --version, java -version, terraform version and aws --version, through the ! prefix in this session.
    - Applying am-5.patch, its checks, and commit d68c7db.
    - Every approval.

  TEST RESULTS:
  - Phase 17 final sbt check, by test-engineer, once, on 1782097 plus untracked Markdown:
    - Command: `sbt -Dsbt.color=false -Dsbt.supershell=false check`
    - exit 0
    - sbt "Total time: 741 s (0:12:21.0)", about 12.5 min wall time.
    - All gate steps printed [success].
    - Eight per-project summary lines, all Failed 0 and Errors 0, in printed order: 428, 153, 361, 640, 465, 239, 137, 71. sbt does not label them by project.
    - No grand total was printed. The sum of 2494 is the orchestrator's.
    - 158 munit suite lines, all "0 failed, 0 ignored".
    - Not run, by design: storage/It, tests/It and storage/DockerTest. They are compiled and format-checked only.
    - The log is scratchpad-only (<scratchpad>/check.log) and is not archived.
    - The alias's markTestRun step wrote .claude/.last-test-run.
  - Observed fact, not resolved: Phase 16 open item 5 (hadoop 360 passed and 1 skipped against 361). In Phase 17 no summary line shows a skip.

  VALIDATION RESULTS:
  - code-reviewer round 1: REQUEST CHANGES, with 0 blocking, 6 major (M1-M6) and 10 minor findings. M1 was the only factual error: the B version 2 run numbering in final-report section 17.
  - code-reviewer confirmation: APPROVE WITH NITS. M1-M6 and all minor findings were judged FIXED, with M5 and part of M6 resting on human decisions. Nits N1-N3 were raised.
  - code-reviewer pass on section 26, the nits and the alignment: APPROVE WITH NITS.
    - (a) Every project-record and spec citation in section 26 resolves.
    - (b) The author's decisions are never presented as repository records.
    - (c) The N1-N3 fixes are verified.
    - (d) The cross-references agree with section 26.
    - (e) The identifier scan found nothing.
    - Two nits, F1 and F2, are open.
  - The final report has the 25 sections of course-spec.md:2864-2888, verbatim and in order, plus section 26 "Technology choices" and an appendix.
  - Identifier scans of all 13 Phase 17 files found nothing (orchestrator and code-reviewer).
  - Link checks: manual, with no tool, by documentation-engineer; code-reviewer sampled about 40 targets. Anchors were not checked against slug rules.
  - am-5: git log shows d68c7db, which touched the 4 constitutional files. agent-policy.json:124 includes "reports/*". The orchestrator could not run `git apply --check` (refused by the fence); the human applied
  the patch.
  - Constitutional files and docs/agent-runs are unchanged by agents. Only d68c7db, by the human, touched constitutional files.

  ASSUMPTIONS:
  - Items marked "human-run" or "reported by the human" were not seen as command output by the orchestrator, except the four version outputs, which appeared in this session through the ! prefix.
  - The subagent report files are relayed verbatim from this session's hand-back messages. The harness indentation and harness annotation lines were removed.
  - The checksum aggregates depend on the shell locale, which was not recorded because the fence refused `locale`.
  - The "Author's decision, Phase 17" statements in final-report section 26 are the human's own words from this session. The human confirms this at the gate.

  RISKS:
  - The Phase 17 sbt check output, the checksums, the 2494 sum, the d68c7db file list as seen by agents, and the toolchain outputs have no repository file behind them. code-reviewer lists them as "sourced to
  session statement".
  - Demo items 11-15 and 19 (course-spec.md:2896-2917) cannot be shown offline. The stack was torn down after Phase 15.
  - The single ECS service against course-spec.md:2830 ("At least three independently deployable runtime services") has no deviation record.
  - .gitleaks.toml appeared untracked at the repository root during the phase. No agent reported creating it, and it is an unowned path under docs/agents.md section 2.2.
  - In step 3, documentation-engineer read field values (modelId, embeddingModelVersion, prompt version labels) from D1 raw results.jsonl. It reports printing field values only, and no rows.

  MANUAL ACTION REQUIRED: See final-report.md "Human actions".
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: Human Phase 17 gate. Then the commit of the Phase 17 docs, `shasum -a 256 reports/final-report.md` recorded after commit, and the phase-17 record files.

