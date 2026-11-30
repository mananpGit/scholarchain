Use the experiment-engineer agent to run the approved evaluation suite and the documentation-engineer to prepare the results after raw outputs are frozen. 
  
  Required evaluation groups: 
  
  1. Entity resolution
  - Precision, recall, F1, confusion matrix, coverage, unresolved rate, and metrics by matching path.
  
  2. Graph correctness
  - Referential integrity, duplicate rate, orphan rate, coauthor-edge support rate, known small-graph degree, component, path, community, bridge, and k-core tests, and sampled provenance audit.

  3. Retrieval
  - Recall at K.
  - Precision at K when labels support it.
  - Mean reciprocal rank.
  - nDCG when graded relevance labels exist.
  - Results for graph-only, vector-only, and fused retrieval.
  - Optional OpenSearch comparison.

  4. Answer quality
  - Claim support rate.
  - Coauthor-edge, graph-path, and supporting-publication validity.
  - Identifier and numerical accuracy.
  - Contradiction rate.
  - Abstention quality.
  - Human rating rubric for usefulness and clarity.

  5. Performance and elasticity
  - Throughput, p50, p95, p99, errors, scaling delay, recovery time, and estimated cost.

  6. Agentic software factory
  - First-pass acceptance rate by agent.
  - Number of BLOCKED-ON events.
  - Number of ownership violations caught.
  - Number and severity of reviewer findings.
  - Repair iterations per phase.
  - Manual interventions.
  - Tests or hooks that prevented an unsafe action.
  - Agent-generated artifacts that required substantial human rewrite.

  7. Reproducibility
  - Clean-checkout build success.
  - Replay of bounded pipeline.
  - Deployment from approved plan.
  - Ability to regenerate reported tables and plots.

  Freeze raw outputs before writing conclusions.
  Report confidence intervals or variability where repeated runs are feasible.
  State threats to validity and missing data.

  Human clarifications:
  - The cloud stack is torn down and nothing is running. No live commands, no AWS, no credentials, no new live experiment runs, no new window. Running the evaluation suite offline (scripts over archived data,
  sbt tests, local pipeline replays) is expected and allowed.
  - Compute from archived evidence: published raw runs under experiments/results/raw/ and derived outputs under experiments/results/derived/ (A, B version 1, D1, D2, E, F, H), the Phase 8 ingestion evidence
  (docs/agent-runs/phase-08/), test results, docs/agent-runs/ records, load-test results, and git history. Read docs/agent-runs/phase-15/human-gate.md and agent-report.md first.
  - B version 2 raw and derived outputs are held in the runner data root (~/scholarchain-data/experiments/b-emr-spark-scaleout-dev/) and are NOT in the repo. Do not read that folder or any originals/ folder in
  the data root. Cite B version 2 only as quoted in the Phase 15 human-gate, as "evidence held outside the repo". You may read, read-only, ~/scholarchain-data/neptune-prep-20261119/ (the Neptune load CSVs and
  load-report.json) for graph correctness and label checks. Other read-only inputs under ~/scholarchain-data/ (other than the B version 2 folder, any originals/ folder, and anything with credentials) and local
  build outputs under modules/**/target/ may be used when the plan names them; results that rely on them must say "input held outside the repo". Never print account IDs, bucket names or hostnames.
  - For each of the seven groups say: measured (source path), computed offline (method), or not measurable now (why). Do not invent results or present estimates as measurements.
  - If a group cannot be measured at all without the live service, mark it not measurable now, say what archived evidence gives a partial answer (for example D1 results for claim support), and give a rough cost
  and effort for a minimal live window so the human can decide. Do not plan or run the window.
  - The E results keep their stated limits (harness reciprocal-rank fusion, oracle graph seeds, circular collaborator labels, community index fallback).
  - Factory statistics come from docs/agent-runs/ records (there is no tally.md). State the method and its limits; several subagent reports are not recoverable.
  - Read docs/agents.md for ownership and the course spec for the Phase 16 section before planning. Respect ownership. Do not write under docs/agent-runs. Do not touch the worktree phase-15-zstd. Do not commit;
  the human commits.

  Process: do not run anything yet. First write a plan, one entry per evaluation group (1 to 7): the data source, the method, whether it is measured, computed offline, or not measurable now (and why), which
  agent does it, and where the output will go. Keep the plan to about two hours of agent time. Prefer deterministic computations over archived data; defer the rest as not measurable. Stop and wait for the human
  to approve the plan. After approval, run it, freeze the raw outputs, then prepare the results.