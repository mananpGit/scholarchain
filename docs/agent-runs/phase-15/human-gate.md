# Phase 15 human gate

## Decision
ACCEPTED WITH OPEN ITEMS.
The five gate criteria are met on the evidence, with two qualifications: the B version 2 raw runs are not in the repo and are not published for this submission (open item 1), and clock synchronization was not independently measured (criterion 2). Written Sunday 2026-11-29.

## Accepted commit
Commit Hash: 1f5b25cd3cd65392a7db0f99061b6a8d399303a0 (derived outputs for all 14 published runs, re-derived from the published copies, publish_raw.py --check-derived exit 0, and the E reproduction file regenerated: REPRODUCIBLE). The E raw runs are in 17550ca84e63e8f2d69b6df3e18205804204f5e2. The E commits carry a "phase 16" label although the work belongs to Phase 15 (E was built in the phase-16-bench worktree for this work order).

## Overview
Experiments run: A (Spark at minimum capacity), H (Hadoop local export), B (scale-out: version 1 failed, version 2 two runs), D1 and D2 (query load and scaling observation), F (task stop and recovery), E (retrieval modes: probe plus two runs, REPRODUCIBLE). Experiment C was replaced by the Phase 8 batch-ingestion evidence as an instructor-approved deviation. The cloud stack was torn down after the Saturday window (S7, clean drift check).

## Criteria
1. At least one scale-out and one scale-in event are shown.
2. Metrics use synchronized timestamps.
3. Raw experiment data is preserved.
4. Costs and limits are stated.
5. Failures are reported, not edited out of existence.

## Results
1. MET on evidence held outside the repo; not published. B version 2 run 20261128T061526Z-4cf5c1, per-cycle table (scaling-events.json, cycles_after_round1_submit): cycle 1 scale-out request at 58.5 s and ready at 214.2 s after the first pending container, scale-in request 13.9 s and release 188.4 s; cycle 2 scale-out request 28.6 s, ready 177.5 s, scale-in request 0.3 s, release 694.5 s (flagged: not a clean delay measurement); cycle 3 request at 58.7 s with no instance. Round 1 is a null scale-out test (starting node still present at submit). AWS-side instance created, ready and ended times are recorded. Run 20261127T163210Z-011ff4: five scale-out requests, none fulfilled (59 RunInstances refusals, Client.VcpuLimitExceeded, 24 vCPU limit; quota-notes.txt), initial scale-in observed. D2: no scale-out in either run. These runs are in the runner data root with checksums and their originals. The values above are quoted from their derived outputs there. Those outputs are not committed, because derived outputs are committed only after re-derivation from published raw (open item 1).
2. PARTLY MET. All derived event times are on one UTC timeline; AWS-side instance times carry explicit offsets and are converted. Clock skew between the runner and AWS was not measured.
3. MET. A, H, B version 1, D1, D2, F and E raw runs are published create-only with checksums, and their derived outputs are committed. B version 2 raw is preserved unmodified in the runner data root with SHA256SUMS and its originals; it is not published (open item 1).
4. MET. Billing as of 2026-11-29 (console values lag): AWS 21.58 USD (forecast 22.30), Anthropic API 2.33 USD, Voyage 0 USD (3,134,023 tokens used, 196,865,977 remaining of a 200,000,000 free allowance, inferred). Total about 23.91 USD. Monthly spend limit set to 27 USD, down from 1000. Per-experiment figures in the reports are derivation estimates, not bills (B version 2: 2.42 and 2.24 USD against a 6.0 ceiling). Limits: EC2 vCPU quota of 24 (blocked B version 2 run 1; an increase to 40 was requested about 17:20Z on 2026-11-27 and was not approved as of 19:50Z), service workflow deadline, caps in each manifest.
5. MET. Reported and kept: A attempts 1 and 2; B version 1 (AddInstanceFleet target must exceed 0); B version 2 run 1 scale-out never fulfilled (quota, above); B version 2 run 2 round r2f FAILED after 410 s with 26 task failures, cause not investigated (derived reason "Unknown Error"); one live demo query returned WORKFLOW_DEADLINE_EXCEEDED (HTTP 504, abstention DEADLINE_EXCEEDED, retryable, audit record written), recorded in demo-result.json in the runner data root, outside the repo. Timing and evidence-count figures seen during the demo are not in a saved file and are not cited.

## Human decisions
- No rerun of B. B version 2 raw is not published: the account ID is inside 54 compressed .zstd Spark event logs that reredact.py and publish_raw.py could not read, and the collector's early text-style redaction corrupted 4 of them (parts 5 and 6 of run 1, parts 1 and 6 of run 2). A zstd-capable build in worktree phase-15-zstd was reviewed (request changes, 1 major) and stopped, not merged: remaking the 4 files from the originals needs more tooling and the time went to Phases 16 and 17.
- Experiment C replaced by Phase 8 evidence (instructor approval; see Instructor records).
- P15 satisfied through the Saturday S7 apply, not a separate apply.
- Neptune graph deleted without a final snapshot (rebuildable from load files).
- D2b drafted, not run. Hadoop MapReduce ran only locally.
- Monthly spend limit lowered to 27 USD.

## Instructor records (paraphrased by the human)
- C replacement: approved by the instructor; the approval allowed replacing Experiment C with the Phase 8 batch-ingestion evidence.

## Evidence locations
- Raw runs: experiments/results/raw/<experiment>/<run>/ (14 runs: A 3, B version 1, D1 2, D2 2, E 3, F 2, H 1).
- Derived outputs: experiments/results/derived/<experiment>/<run>/ (same 14 runs; E reproduction file in the run-2 folder).
- Manifests: experiments/manifests/. Collectors and publisher: experiments/collectors/. Derivations: experiments/analysis/. Runner: scripts/run-experiment.sh.
- Runbooks: docs/operations/saturday-window-runbook.md, docs/operations/neptune-window-runbook.md; apply rows: infra/terraform/runtime/README.md.
- Experiment C substitute evidence: docs/agent-runs/phase-08/vector-ingestion-evidence.md.
- Held outside the repo: B version 2 raw and derived outputs, demo-result.json, window plans and logs (runner data root).

## Open items
1. B version 2 raw is not published. If time allows later: finish the zstd work (collector regression, timeout, truncated-file policy), remake the 4 corrupted event-log copies from originals, re-redact, publish, derive, addendum to this gate.
2. Clock synchronization not measured.
3. Subagent reports E-1, E-3, E-4, E-5, E-6 and several earlier ones not recovered (see agent-report.md).
4. Older manifests (A, H, D1, D2, F) refuse --mode check at HEAD after later collector changes; reproduce from approval commits.
5. Real LLM adjudication in entity resolution not run (Phase 5 item).
6. Phase 14 open item 14: the smoke test passes an answer whose only claim is unverified.
7. Perpetual task-definition replacement on every plan (runtime README, Known issue).
8. Fence finding from documentation-engineer, for factory-engineer.
9. Round r2f cause not investigated.
10. E limits: harness reciprocal-rank fusion, oracle graph seeds, circular collaborator labels, community index fell back to researcher-profile-v1.
11. Image scan counts HIGH 50, MEDIUM 67.
12. The API Gateway access log group was destroyed at teardown (E raw has its own records).
13. agent-report.md open item 6 (derived outputs not committed) is out of date: the derived outputs were committed after the report was compiled, in the accepted commit above.
14. agent-report.md open item 4: the state of the vCPU quota increase was not checked.
15. agent-report.md statements that B version 2 will be published in a later commit or is blocked on experiment-engineer (RISKS, BLOCKED-ON OWNER, section 2, open item 1), and the manual actions "Push main" and "Paste extract E-2", predate the decision to stop the zstd work and the later steps; this gate is current. The "about 85 min of cluster time" on the A line is taken from the B manifest cost note and is not verified for A.
