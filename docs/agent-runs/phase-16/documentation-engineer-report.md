STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Phase 16, prepare results. Write docs/report/evaluation/phase-16-evaluation.md from the frozen run 20261130T015925Z-cee40b only, check SHA256SUMS, and check the relative links.
  FILES CREATED: /Users/mananpatel/CS441/scholarchain/docs/report/evaluation/phase-16-evaluation.md
  FILES MODIFIED: none
  COMMANDS RUN: see "Command replay" below. Everything was local and read-only apart from the one Write. No AWS, no network, no live commands, nothing read under ~/scholarchain-data/, nothing written under
  docs/agent-runs/, nothing committed.
  TEST RESULTS: N/A (documentation only)
  VALIDATION RESULTS: SHA256SUMS 14/14 match. Every relative link resolves (8 unique targets, exit 0). The identifier scan of the new file found no matches. All relevant figures were found in the frozen outputs
  and none had to be dropped; the figures not taken from them are listed in item 7.
  ASSUMPTIONS: (1) The code-reviewer APPROVE after one repair round and the orchestrator's provenance.json diff are cited as orchestrator statements. Neither exists as a file in the repository
  (docs/agent-runs/phase-16/ does not exist). (2) The DOI attribution for the work CONFLICT outcomes and the "parser limitation" explanation for hadoop 361 vs 360+1 skipped come from the work order. The frozen
  outputs record the outcomes and the counts, not the causes, and the report says so.
  RISKS: (1) Gate item "labels are versioned / independently reviewed": g3-retrieval.json `benchmark.status` reads "DRAFT - labels pending independent human review (course-spec.md:2136)", version 0.1.0-draft. I
  reported this as it stands in sections 1 and 6; it weakens the gate claim for the retrieval labels. (2) While surveying, I printed metric rows (set, run, json_path, value, with no identifiers or record data)
  from g5-measured.csv once with grep. I then switched to g5-performance.json, which holds the same values. No raw data records were printed. Only headers and counts were read from g1-per-row.csv,
  g6-hand-check-sample.csv and the rating sheet.
  MANUAL ACTION REQUIRED: The human reviews and commits docs/report/evaluation/phase-16-evaluation.md (currently untracked). Optionally, the human installs lychee or markdown-link-check for a tool-based link
  check.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: Human evidence review of the report against the Phase 16 gate (SPEC lines 2136-2140), then a human commit.

  1. Task and scope
  - In scope: the single report file. Declined: nothing.
  - I did not replay the run steps in the manifest (selftest, clean-build, regen, run.py). The work order forbids live commands, and run.py is human-run only. The report states this.

  2. Changes
  - Created /Users/mananpatel/CS441/scholarchain/docs/report/evaluation/phase-16-evaluation.md with the 8 required sections and a gate-items table in section 1. Each figure cites a RAW/DER file plus a JSON key or
  table.

  3. Evidence map (main figures)
  - Group 1: RAW g1-entity-resolution.json `held_out_results`, `population_decision_counts`, `blocking_recall_quoted` and `cross_check_evaluation_report` (48/48), plus DER tables.md "Group 1".
  - Group 2: RAW g2-graph.json:
    - `counts_vs_load_report`, `referential_integrity` and `duplicates`
    - `orphans_by_label` and `coauthor_edge_support` (17763/17763, Wilson [0.999784, 1.0])
    - `provenance_audit` (30/30 nodes, 30/30 edges) and `small_graph_algorithm_tests`
  - Group 3: RAW g3-retrieval.json `per_run`, `benchmark`, `reproduction_file`, `per_question_identity` and `community_index`, plus DER tables.md "Group 3".
  - Group 4: RAW g4-answers.json `per_run.*` and `live_answer_window`. The rating sheet has 20 items, all blank (grep counts).
  - Group 5: RAW g5-performance.json:
    - `d1_offline` (p50/p95 per level, spreads, p99 not estimable)
    - `measured_from_derived` (D1 throttling 1/16 at concurrency 16, 5/20 and 9/24 at 64; F recovery; A, B v1, D2, H)
    - `quoted` (billing console totals; B v2 cycles and quota failure, held outside the repo)
  - Group 6: RAW g6-factory.json `totals` (8 BLOCKED-ON lines / 41 MANUAL ACTION REQUIRED lines / 18 repair files, approximate), `cut` and `limits`.
  - Group 7 and reproducibility: RAW g7-reproducibility.json:
    - `clean_checkout_build` (exit 0, 2494 tests, 0 failed; hadoop 361/0 per module vs 360 passed + 1 skipped on the totals line)
    - `regeneration` (14 runs, all exit 0; provenance.json differs in 14/14; 63 other files identical after masking)
    - Also RAW determinism.json (11/11 BYTE-IDENTICAL) and scan.json (12 files per stage, 0 findings, both stages).
  - B v1 reason, r2f failure and the demo WORKFLOW_DEADLINE_EXCEEDED: quoted from docs/agent-runs/phase-15/human-gate.md criterion 5 and labelled as such.

  4. Command replay (all exit 0 unless noted)
  - `ls -la` / `wc -c` on the raw and derived folders: 0
  - `shasum -a 256` on the 14 raw files into the scratchpad: 0
  - `cat SHA256SUMS`: 0
  - `sed` prefix strip piped to `diff - SHA256SUMS`: 0 (no differences). An earlier attempt using a variable path was refused by the fence (blocked, not run).
  - `cat` tables.md, provenance.json, index.json, run-meta.json, determinism.json and scan.json: 0
  - Read g1, g4, g6 and g7 JSON: OK
  - `grep` / `sed -n` on g2, g3 and g5 JSON: 0. One `awk` call was refused by the fence.
  - `grep -A6 | paste` extractions from g5-performance.json: 0
  - `wc -l`, `sed -n` and `grep` on human-gate.md: 0
  - `sed -n 2071,2140p` on course-spec.md: 0
  - Header and line counts on the CSVs: a `for` loop and `head -q` failed (fence refusal; head usage error). `head -n1` plus `wc -l`: 0
  - Rating-sheet grep counts: 20 items, 0 numeric ratings, 20 rows ending blank. The middle `grep -o | wc -l` printed 0 matches.
  - Manifest `grep`, `sed -n` and `shasum`: 0 (sha 1e3ac350..., matches index.json)
  - `shasum` of SHA256SUMS: 0 (45e532dc..., matches DER provenance.json)
  - `git log` / `git show --stat`: 0
  - `command -v lychee; command -v markdown-link-check`: exit 1 (neither is installed)
  - `ls -d` on all 8 link targets: 0
  - Identifier `grep` on the new file: exit 1 (no matches, the desired result)
  - `git status --short`: 0 (only docs/report/evaluation/ is untracked)

  5. Link check
  - lychee and markdown-link-check are not installed. Manual check instead: I extracted the unique relative link targets with grep and sed (8 targets) and resolved each one from docs/report/evaluation/ with `ls
  -d`. Exit 0, all 8 exist. There are no external links.

  6. Gate result: PASS (link check, evidence review). Command replay: NOT RUN for the manifest run steps, by work-order restriction.

  7. Figures not found in the frozen outputs (omitted or cited elsewhere, never estimated)
  - The code-reviewer APPROVE verdict for Phase 16: no file exists, so it is cited as an orchestrator statement.
  - The orchestrator's provenance.json three-value diff: cited as an orchestrator check.
  - The B v1 failure reason, B v2 r2f failure and the demo deadline result: in GATE15 only, quoted from there.
  - Ownership violations caught, and tests or hooks that prevented unsafe actions: no field in g6-factory.json, listed under missing data.
  - Hand-check verdicts for the g6 sample: none are recorded.
  - Identifier type (DOI) behind the work CONFLICT outcomes: not recorded, so the work-order attribution is stated as such.
  - Per-type retrieval groups (type:community, type:institution, type:topic) exist in g3-retrieval.json but are not tabulated in DER tables.md, and the report does not quote them.

  Routing suggestions
  - experiment-engineer: add a g6 field for refusals or ownership violations caught, if a reliable source exists, and record hand-check verdicts for the g6 sample.
  - Human: independent review of benchmark-v1.json labels to clear the DRAFT status, and filling in the rating sheet.