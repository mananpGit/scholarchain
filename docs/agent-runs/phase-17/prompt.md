Use the documentation-engineer agent to create the complete ScholarChain documentation from verified repository state and archived experiment evidence.
  
  Required documentation:
  - README.md with student name, university email, project summary, architecture, prerequisites, exact build commands, exact local test commands, exact Terraform plan commands, deployment path, bounded data-run
  path, query examples, cleanup path, and known limitations.
  - docs/architecture.md with build-time and runtime diagrams.
  - docs/agents.md already owned by factory-engineer and referenced, not rewritten.
  - docs/data-lineage.md tracing source dataset to Hadoop output, Spark output, stores, evidence, and answer.
  - docs/threat-model.md covering prompt injection, data poisoning, credential exposure, over-permission, denial of service, destructive commands, and provenance tampering.
  - docs/service-limits.md recording the current verified limits and Region availability used by the implementation.
  - docs/runbook.md covering deployment, smoke tests, common failures, rollback, incident escalation, and cleanup.
  - docs/evaluation.md with methods, raw-result pointers, tables, plots, uncertainty, and threats to validity.
  - reports/final-report.md with problem, motivation, architecture, implementation, agentic workflow, experiments, results, costs, failures, lessons, and limitations.
  - docs/demo-script.md for the final demonstration.
  - An API specification or route reference.
  - A complete deliverable index.
                                                                                                                                                                                              
  Rules:
  - Replay commands before documenting them.
  - Do not invent successful results.
  - Link every result table to raw or derived evidence.
  - State when an optional component was not implemented.
  - Do not edit docs/agents.md or constitutional artifacts; route corrections to factory-engineer.

  After documentation, use code-reviewer for a final read-only repository review and test-engineer for a final test run.
  Create a release manifest containing commit SHA, image digests, Terraform plan checksum, dataset snapshots, run IDs, prompt versions, model versions, test counts, and artifact checksums.

  Human clarifications:
  - Plan first, then STOP for my approval. Do not commit.
  - Offline only: no AWS, credentials, network or new experiments. Replay offline commands (build, local tests); for anything that needs the live stack write "not replayed: needs the live stack". Never invent a
  result; if a fact is not in the repo write "not recorded".
  - Build from verified repo state: the Phase 15 and 16 records, experiments/results, and docs/report/evaluation/phase-16-evaluation.md (summarize and link it; do not contradict it and carry its limits). The
  untracked drafts in ~/CS441/scholarchain-16-17 are boilerplate: take the structure only. Link every result table to its evidence.
  - B version 2 evidence is held outside the repo: cite it only as quoted in the Phase 15 gate.
  - Paths: final report is reports/final-report.md, API reference is docs/api.md, release manifest is docs/release-manifest.md (image digests, plan checksum, dataset snapshots: from existing records or "not
  recorded"; commit SHA is HEAD when you start).
  - README: student name Manan Patel, email as the literal TODO_EMAIL. State which optional components were not implemented.
  - Never print or write account IDs, bucket names, hostnames or key material, or raw data rows. Write nothing under docs/agent-runs. Do not edit docs/agents.md. Do not touch other worktrees.
  - code-reviewer's final review must list every claim it could not trace to a file.