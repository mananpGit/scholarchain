**Plan as approved (orchestrator)**
  - Common flow:
    1. experiment-engineer builds the scripts and the manifest.
    2. code-reviewer reviews them.
    3. The human commits.
    4. Two runs, which must be byte-identical, are frozen create-only to experiments/results/raw/p16-offline-eval/<run-id>/, with derived tables in experiments/results/derived/p16-offline-eval/<run-id>/.
    5. documentation-engineer writes docs/report/evaluation/phase-16-evaluation.md.

    The budget was about two hours of agent time.
  - Group 1, entity resolution: measured, plus an offline cross-check. The source is the Phase 5 evidence. The method is an independent confusion matrix, Wilson CIs, per-path metrics, and coverage and unresolved
  rate, cross-checked against evaluation-report.json.
  - Group 2, graph correctness: computed offline from the Neptune load CSVs (input held outside the repo):
    - integrity, duplicates, orphans and coauthor-edge support via authored.csv;
    - a seeded provenance audit;
    - the spark small-graph tests, measured via sbt check.

    Degree, component and coreness were not recomputed.
  - Group 3, retrieval: measured from E runs abd8b1 and 0f868b, with bootstrap CIs over questions and run deltas computed offline. E limits are kept. OpenSearch is not measurable now.
  - Group 4, answer quality: computed offline from D1 results.jsonl: claim support, abstentions, and identifier, edge, publication and numerical validity.
    - Not measurable now: contradiction rate, abstention quality, graph-path validity on E, and human ratings.
    - The rating sheet is generated blank.
    - The live window is "not run: cost cap". The estimate is about 2-3 h of stack time, about 3-6 USD AWS, under 1 USD Anthropic, and about 4-5 h of human effort.
  - Group 5, performance and elasticity: measured from the D1, D2, F, A, B version 1 and H derived outputs and the Phase 8 evidence. B version 2 is quoted from the Phase 15 gate only.
  - Group 6, factory: computed offline from docs/agent-runs/** and git log, with stated limits.
  - Group 7, reproducibility: clean-checkout sbt check, the H local rerun, regeneration of the derived tables, and publish_raw.py --check-derived. The EMR replay and deployment are not measurable now.

  **Human changes on approval**
  1. Time box: at about 75 min, cut the group 6 hand-check and the group 7 H rerun first; protect groups 1, 3, 4 and 5.
  2. sbt check runs once, and its counts are an input file. The byte-identical comparison covers the scripts only.
  3. D1 intervals resample by question, with abstentions reported per run. This was later replaced; see Deviations.
  4. No bucket names, hostnames or account IDs in outputs; the redaction and account-ID scan runs before freezing.
  5. Live window: "not run: cost cap", with the estimate labelled as an estimate.
  6. The rating sheet is generated and left blank.

  **Human decisions at the repair round**
  - D1 latency: per-run p50/p95, with the run-to-run spread as the uncertainty.
  - Claim support: the answer is the unit, plus distinct claims.
  - Bucket literals: read in memory from load-report.json and the provenance files, never printed or written; the freeze is refused on an empty set.
  - Prep files: pinned by keyed HMAC through redact.py.
  - Group 6 cut rule.
  - Time boxes: 30 min for the repair and 15 min for the re-review, with no third round.

  **Resolution of review findings**
  - F1 fixed.
  - F2, F3 and F4 cut under the group 6 rule.
  - F5 fixed by decision 1, F6 by decision 2, F7 by decision 3 and F13 by decision 4.
  - F8-F12 and F14-F22 fixed, as confirmed by the re-review.
  - N1 fixed.
  - N2 fixed by rewording; PYTHONHASHSEED is no longer set.
  - N5 fixed.
  - N3 resolved: the human runs step 5 (manifest run_steps_who).
  - N4 not fixed: s3vectors:// hosts and hosts under 6 characters are not collected as literals. It was outside the approved follow-up and remains an open item.

  **Steps 2-4 and step 5**
  - SCRATCH: /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/5cf07cbd-c8d8-4286-8fc4-89101dca2bb9/scratchpad/p16
  - sbt, JUnit, mapping and regeneration results are as in agent-report.md TEST RESULTS and VALIDATION RESULTS.
  - Step 5 was run by the human: run 20261130T015925Z-cee40b, exit 0, frozen, committed as a692f45.

  **Orchestrator check of the provenance.json "differing" flag**
  - I diffed the committed experiments/results/derived/d1-query-load-1task-dev/20261126T135950Z-749c1c/provenance.json against the regenerated copy in scratchpad p16/regen. Exactly three values changed:
    - head_commit: 17550ca... to 0b2ad67...
    - the recorded sha256 of summary.json: eaa9ca... to de3b95...
    - the recorded sha256 of tables.md: c61bcc... to 0ba083...
  - shasum of the regenerated summary.json and tables.md equals the new values.
  - experiment-engineer's "4 lines" was an inference; the diff shows 3 changed values.

  **Report and corrections**
  - docs/report/evaluation/phase-16-evaluation.md has eight sections, which the orchestrator confirmed: summary, per-group status, measured facts, interpretation, negative results, threats to validity, missing
  data, and reproducibility and evidence. It is committed as 8e038d3.
  - Gate assessment after correction 1:
    - Bullet 1: partly met. E labels met; ER labels met; group 2 and 4 offline checks partly met.
    - Bullet 2: met.
    - Bullet 3: met.
    - Bullet 4: met.
  - Assumptions that turned out wrong:
    - The report first paraphrased the gate as requiring labels to be "independently reviewed", and the orchestrator repeated that in its summary. Gate bullet 1 is about who generated the evaluation data. Fixed in
  correction 1.
    - Distinct cited IDs and distinct checked numbers behind identifier and numerical accuracy are not recorded in g4-answers.json, so the caveat says "unknown".
    - "The test reports show 360/1" is not in the frozen outputs, which hold only the sbt totals line. It is now attributed to the orchestrator.
    - Review 1's count of 3 distinct answer texts in the rating sheet was wrong: there are 5, as code-reviewer confirmed in its re-review.

  **Rule slips (kept, not edited out)**
  - experiment-engineer, step 1: during schema inspection it printed raw rows from the Neptune load CSVs to its session output, and a bucket name appeared in that output. The name was not written to any file. The
  human then set the rule "never print raw rows from data files; column names and counts only".
  - documentation-engineer, report: it printed metric rows from g5-measured.csv once (set, run, json_path, value, with no identifiers or record data), then switched to g5-performance.json.
  - Orchestrator, planning, both before the human's rule:
    - head -c 1500 of one D1 results.jsonl printed one raw answer record.
    - ls of the ~/scholarchain-data/ top level printed entry names, including names of files the instructions say not to read. Nothing was opened.

  **Failures**
  - None in the frozen run: step 5 exited 0 (reported by the human), and sbt check exited 0.
  - Self-test failures during the build were fixed in the test and kept in the reports: 71/72 and 70/72.
  - Review 1 returned REQUEST CHANGES, with 1 blocking, 10 major and 11 minor findings.
  - Fence and guard refusals of the agents' and orchestrator's own command forms were all rewritten in allowed forms.

  **Deviations**
  - D1 intervals: resampling by question was impossible, because all 136 requests asked one question. Replaced by per-run p50/p95 with the run-to-run spread (human decision).
  - Claim support uses the answer as the unit, not the claim (human decision).
  - Group 6: first-pass acceptance, reviewer severity counts and refusal counts were cut. Ownership violations caught, and hooks that prevented unsafe actions, are not reported.
  - Group 7: the H local rerun was cut under the time box and tagged not measurable now, because the script is human-run only and its checksums are keyed with the data-root key.
  - Step 5 was human-run, because it reads the redaction key: the floor guard refuses it for agents, and CLAUDE.md forbids agents to read key material.
  - OpenSearch comparison: not measurable now.
  - One combined manifest and run covered all seven groups.

  **Limits carried into the report**
  - D1 is one question asked 136 times, so answer quality is repeat variability on one question, with no cross-question coverage.
  - The 37-question answer mode never ran ("not run: cost cap"), and the live-window figures are an estimate.
  - Latency uncertainty is the run-to-run spread. Resampling by question was impossible, and p99 is not estimable.
  - The hadoop per-module summary shows 361/0, while the sbt totals line shows 360 passed and 1 skipped.
  - Degree is covered only incidentally, and one path hit and one component hit are incidental too.
  - Contradiction rate, abstention quality against labels, and human ratings were not collected; the rating sheet is blank.
  - B version 2 scaling is cited only as quoted in the Phase 15 human gate, as evidence held outside the repo.
  - The H rerun was not measurable.
  - Group 6 reports only BLOCKED-ON, repair-file and MANUAL ACTION REQUIRED counts, labelled approximate. Several subagent reports are not recoverable.
  - E limits: harness RRF, oracle graph seeds, circular collaborator labels, and the community index fallback to researcher-profile-v1. Per-question run deltas are 0 by construction.
  - The group 2 inputs are held outside the repo and pinned by keyed hash. The provenance audit is a mapping check on sampled researcher nodes and coauthor edges plus format-only checks, not a trace back to source
  records. Node degree, component and coreness were not recomputed.
  - Entity resolution: one labeler. Degenerate CIs on the exact-id and deterministic paths are not quoted. The probabilistic path rests on n=10, and the LLM path used a fake client.
  - Pooled claim support rests on 8 and 4 distinct claim IDs.
  - Graph-only (n=16) and fused (n=23) are scored on different question sets.
  - Costs are derivation estimates, except the console totals the human reported in Phase 15.

  **Human actions**
  1. Done: docs/report/evaluation/phase-16-evaluation.md committed as 8e038d3.
  2. Record the Phase 16 human gate under docs/agent-runs/phase-16/, which has no owning agent, and save these report files there.
  3. Optional:
     - fill in the rating sheet;
     - a second, independent annotation of the E labels;
     - a new benchmark version recording the review (experiment-engineer).

  **Open items**
  1. benchmark-v1.json status still says DRAFT despite its review block.
  2. The rating sheet is blank.
  3. Answer mode on the 37-question benchmark was not run; contradiction rate and abstention quality were not measured.
  4. The hadoop parser does not count the skipped test.
  5. g7 masking does not cover the output hashes in provenance.json.
  6. There is no dedicated degree test, and the small-graph mapping is keyword-based.
  7. N4: s3vectors:// hosts and short hosts are not collected as scan literals.
  8. The run's exit code and the hadoop cause are not recorded in the frozen outputs.
  9. Distinct cited IDs and checked numbers are not recorded.
  10. The group 6 hand-check verdicts are not recorded.
  11. The E per-question identity boolean is not in tables.md.
  12. clean-build gives a tarfile.extractall DeprecationWarning under Python 3.14.
  13. Carried from Phase 15:
      - B version 2 raw not published;
      - clock synchronization not measured;
      - real LLM adjudication not run;
      - round r2f not investigated;
      - the Phase 14 smoke item;
      - perpetual task-definition replacement;
      - image scan counts;
      - unrecovered earlier subagent reports.

  **Report files**
  Each file holds the verbatim subagent report, unchanged:

  | File | Contents |
  | --- | --- |
  | experiment-engineer-report.md | build, step 1 |
  | code-reviewer-report.md | review 1, REQUEST CHANGES, F1-F22 |
  | experiment-engineer-repair-report.md | repair round |
  | code-reviewer-confirmation-report.md | re-review, APPROVE, N1-N5 |
  | experiment-engineer-followup-report.md | N1, N2, N5 |
  | experiment-engineer-run-report.md | steps 0 and 2-4 |
  | documentation-engineer-report.md | the report |
  | documentation-engineer-correction-1-report.md | the gate bullets |
  | documentation-engineer-correction-2-report.md | four edits |
