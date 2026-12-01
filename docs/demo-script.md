# ScholarChain final demonstration script

Owner: documentation-engineer. This script describes the repository at commit `1782097`. It has two kinds of segment:

- **Offline segments** use only files committed in the repository, or a recorded result. They can be shown today.
- **Live segments** need the deployed AWS stack. Each is marked **not replayed: needs the live stack**. The stack was torn down after Phase 15 ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) line 11), and Phase 16 did not reopen it. Source for Phase 16: the human gate, "Scope": "Offline evaluation over archived evidence. No AWS, no credentials, no paid model queries, no new live window (stack torn down; cost cap)" ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md)). The Phase 15 gate records the teardown itself: "The cloud stack was torn down after the Saturday window (S7, clean drift check)" ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Overview").

Whether and when a live window is reopened for the recording is a human decision. It needs a human-run plan and apply (see [docs/runbook.md](runbook.md)). Video link: https://youtu.be/QeE0qAaYfmY.

**Recording rules.** Show no account IDs, ARNs, bucket names, host names, API keys, or the service URL. Show no raw data rows (no CSV or JSONL rows from the raw folders) and no answer texts from raw files. Use `<api-host>` on screen in place of the host, and keep the API key in an environment variable that is never echoed.

Related documents: [README.md](../README.md), [docs/deliverables.md](deliverables.md), [docs/version-record.md](version-record.md), [docs/architecture.md](architecture.md), [docs/data-lineage.md](data-lineage.md), [docs/api.md](api.md), [docs/service-limits.md](service-limits.md), [docs/threat-model.md](threat-model.md), [docs/evaluation.md](evaluation.md), [docs/runbook.md](runbook.md), [docs/release-manifest.md](release-manifest.md), and [reports/final-report.md](../reports/final-report.md).

## Part A. Offline segments

### A1. Repository tour

| Show | Where | Status |
| --- | --- | --- |
| Project summary and module boundaries | [CLAUDE.md](../CLAUDE.md), "Module dependency boundaries" | ready |
| The seven modules | [modules/](../modules/): `core`, `entity-resolution`, `hadoop`, `spark`, `storage`, `rag`, `services` | ready |
| Cross-module and adversarial test project | [tests/](../tests/) | ready |
| Dataset manifest, schemas, licences, samples | [datasets/dataset-manifest.yaml](../datasets/dataset-manifest.yaml), [datasets/samples/](../datasets/samples/) | ready |
| Terraform and operational scripts | [infra/terraform/](../infra/terraform/), [infra/scripts/](../infra/scripts/), [scripts/](../scripts/) | ready |
| Experiment manifests and immutable raw results | [experiments/manifests/](../experiments/manifests/), [experiments/results/raw/](../experiments/results/raw/), [experiments/results/derived/](../experiments/results/derived/) | ready |
| Deployment and release records | [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md), [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md) | ready |

Suggested command on screen: `ls` and `ls modules`. Not replayed for this script, though both are read-only.

### A2. The agent system

| Show | Where | Status |
| --- | --- | --- |
| Orchestration model and ownership table | [docs/agents.md](agents.md) sections 1 and 2 | ready |
| One agent role file (18 exist) | for example [.claude/agents/documentation-engineer.md](../.claude/agents/documentation-engineer.md) | ready |
| Escalation rules: human-only plan, apply, EMR submit, `course` environment | [docs/agents.md](agents.md) section 4 | ready |
| Hooks: fence, floor guard, secret guard, Stop hook | [.claude/hooks/](../.claude/hooks/), including `agent-fence.sh`, `dangerous-command-guard.sh`, `secret-guard.sh`, `test-stop.sh`; policy data in `agent-policy.json` | ready |
| A refused probe | `.claude/hooks/validate-agents.sh --all` prints the fence and guard probe results. Run by the human or the orchestrator. | not replayed for this script |
| Dangerous-command hook blocking a harmless probe (demo item 4) | In a Claude Code session, the human asks for `echo 'terraform destroy'`. `dangerous-command-guard.sh` blocks it with the floor invariant `[terraform-apply-destroy]`, as recorded in [docs/agent-runs/phase-01/human-gate.md](agent-runs/phase-01/human-gate.md) lines 58-62. The command only prints text, so it is harmless even if it ran. | run live in Claude Code by the human; not replayed here |
| Deterministic gate (demo item 5) | `.claude/hooks/test-stop.sh` (Stop hook) requires `sbt check` after source changes ([docs/agents.md](agents.md) section 6) | ready |
| A phase report and a repair record (demo item 6) | Phase report: [docs/agent-runs/phase-05/agent-report.md](agent-runs/phase-05/agent-report.md). Repair record: [docs/agent-runs/phase-05/phase-05-evidence/repair-01.md](agent-runs/phase-05/phase-05-evidence/repair-01.md) ("Repair 01: M2, a rerun could overwrite a human-labelled queue file", with finding and change). Read only. | ready |
| One phase folder with its human gate | for example [docs/agent-runs/phase-16/](agent-runs/phase-16/) and its [human-gate.md](agent-runs/phase-16/human-gate.md) | ready |

### A3. `sbt check` result

- **Recorded result (Phase 17 final run).** test-engineer ran `sbt -Dsbt.color=false -Dsbt.supershell=false check` from the repository root on 2026-11-30, on HEAD `1782097` plus untracked Markdown docs only. Exit 0. Every gate step printed `[success]`. The final step printed `Total time: 741 s (0:12:21.0)`; the whole run took about 12.5 minutes. sbt printed eight per-project summary lines, all with `Failed 0, Errors 0`, in this order: 428, 153, 361, 640, 465, 239, 137, 71 passed. sbt does not label which project each line belongs to, so they are not attributed here. sbt printed no grand total; the orchestrator summed the eight lines to 2494. There were 158 munit suite lines, all `0 failed, 0 ignored`. The opt-in suites (`storage/It/test`, `tests/It/test`, `storage/DockerTest/test`) were compiled and format-checked but not run, by design. The full table is in [README.md](../README.md#build-commands). The sbt log was session scratch and is not archived in the repository.
- **Caveat to say aloud.** The Phase 16 gate, open item 5, records that the hadoop sbt totals line read 360 passed and 1 skipped, against 361/0 in the per-module summary ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md) line 37). It stands as the gate states it. The unlabelled Phase 17 lines do not settle it. Observed facts: in Phase 16 one sbt totals line read passed 360, skipped 1, total 361 (`sbt_totals_lines` in [g7-reproducibility.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json)). In Phase 17 no printed summary line shows a skip, and the third line reads `Passed 361`. The cause of the difference is not determined.
- **History (Phase 16, commit `0b2ad67`).** Phase 16 ran `sbt check` once on a clean `git archive HEAD` at commit `0b2ad67`: exit 0, 2494 tests, 0 failed. Source: [experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json) `clean_checkout_build`, as reported in [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md) section 3.7. `git diff --name-only 0b2ad67 1782097 -- modules tests build.sbt project .scalafmt.conf` listed no files (run for this script, exit 0).
- **Live re-run during the recording.** `sbt check` needs no AWS. Whether to run it on camera is the human's choice. Its result would be new evidence and is not recorded here.

### A4. Evaluation evidence walk-through

Follow [docs/evaluation.md](evaluation.md), which summarises the accepted report [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md).

1. The manifest and its approval: [experiments/manifests/p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json) (scripts commit `d16cb84`, approval commit `0b2ad67`).
2. The frozen raw run and its checksums: [experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/), `SHA256SUMS`, `determinism.json` (BYTE-IDENTICAL) and `scan.json` (0 findings).
3. The derived tables: [experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md).
4. One table per group, from docs/evaluation.md section 2. Say which figures are measured, which are computed offline, and which are not measurable now.
5. The negative results (17) and the threats to validity, from docs/evaluation.md sections 5 and 6.
6. The ten open items from the Phase 16 gate, from docs/evaluation.md section 7.
7. Plots: none recorded. Only `*.png.skipped` placeholders exist.

### A5. Recorded live evidence, shown offline

These folders were recorded while the stack was up in Phase 15. Show the derived `tables.md` and `summary.json`, not raw rows.

| Requirement | Recorded evidence | Notes |
| --- | --- | --- |
| Scale-out and scale-in | B version 2 per-cycle figures, quoted in the [Phase 15 human gate](agent-runs/phase-15/human-gate.md) "Results" item 1 | The B version 2 raw and derived outputs are held outside the repository and are not published. Cite them only as quoted in that gate. D2 observed no scale-out ([derived D2 runs](../experiments/results/derived/d2-scaling-observation-dev/)). |
| One failure and recovery | F task stop and recovery: [experiments/results/derived/f-task-recovery-dev/](../experiments/results/derived/f-task-recovery-dev/) | Stop-to-healthy means 28.8 s and 36.5 s, n = 3 per run ([docs/evaluation.md](evaluation.md) section 2.5) |
| Query load | D1: [experiments/results/derived/d1-query-load-1task-dev/](../experiments/results/derived/d1-query-load-1task-dev/) | One question asked 136 times (Phase 16 gate, "Human decisions") |
| Retrieval modes | E: [experiments/results/derived/e-retrieval-modes-dev/](../experiments/results/derived/e-retrieval-modes-dev/) | REPRODUCIBLE across the two headline runs |
| Spark on EMR | A: [experiments/results/derived/a-emr-spark-min-capacity-dev/](../experiments/results/derived/a-emr-spark-min-capacity-dev/) | Attempts 1 and 2 did no step work (negative result 9) |
| Spark execution evidence and graph outputs (demo item 10) | A run 3: [tables.md](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1/tables.md), "Rounds" (five rounds as listed in the file (round-1, round-2, round-2-flagged, round-3, round-4), each COMPLETE, with 0 failed stages and 0 task failures; per-round `output_records_tables`, stages, and tasks) and "Steps". Output table definitions: [PHASE6-ROUND1-SCHEMAS.md](../modules/spark/PHASE6-ROUND1-SCHEMAS.md) to [PHASE6-ROUND4-SCHEMAS.md](../modules/spark/PHASE6-ROUND4-SCHEMAS.md). Graph consistency of the loaded export: [docs/evaluation.md](evaluation.md) section 2.2. | Per-researcher graph output rows are held outside the repository and are not shown. |
| Hadoop | H, local: [experiments/results/derived/h-hadoop-local-export/](../experiments/results/derived/h-hadoop-local-export/) | Hadoop MapReduce ran only locally (Phase 15 gate, "Human decisions") |
| Hadoop execution evidence and counters (demo item 9) | H: [tables.md](../experiments/results/derived/h-hadoop-local-export/20261125T140351Z-e8e736/tables.md) (per job and dataset: input, output, rejected, and whether runs 1 and 2 are equal, J01-DblpExtract to J09-GraphCandidateExport) and [counters.csv](../experiments/results/derived/h-hadoop-local-export/20261125T140351Z-e8e736/counters.csv) (Hadoop counters such as `MAP_INPUT_RECORDS`, `MAP_OUTPUT_RECORDS`, `REDUCE_INPUT_GROUPS`, `REDUCE_INPUT_RECORDS`, for run 1 and run 2). Raw counter files: `counters-run1.tsv`, `counters-run2.tsv` in [raw H](../experiments/results/raw/h-hadoop-local-export/20261125T140351Z-e8e736/). | Show the derived files, not raw rows |
| Deployment evidence | [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) | Phase 14, dev, revision 3. No state, plan, or tfvars file is shown. |
| A failure during the Phase 15 demo | One live demo query returned `WORKFLOW_DEADLINE_EXCEEDED` (HTTP 504) | Recorded in a file outside the repository; quoted in the Phase 15 gate "Results" item 5 |

### A6. Claim verification, offline (demo item 16)

The rag test suites show claim verification, including unsupported claims, with no AWS:

- [ClaimVerifierSuite.scala](../modules/rag/src/test/scala/scholarchain/rag/workflow/ClaimVerifierSuite.scala), for example the test "F2: structural wording from semantic context alone is UNSUPPORTED" (line 421) and "F3: an approximate number word that cannot be checked makes the claim UNSUPPORTED" (line 508).
- [FixRound4Suite.scala](../modules/rag/src/test/scala/scholarchain/rag/workflow/FixRound4Suite.scala), the typed-claim verifier: "v8: a bound metric value VERIFIES and its text is the template's, not the model's" (line 232) and "v8: wrong value, subject, window, kind or field is withheld with a fixed text" (line 248).
- Command: `sbt "rag/testOnly scholarchain.rag.workflow.ClaimVerifierSuite scholarchain.rag.workflow.FixRound4Suite"`. Not replayed in Phase 17. That both suites ran inside the Phase 17 `sbt check` (exit 0; [docs/release-manifest.md](release-manifest.md) section 8) is **inferred, not shown by a repo file**. The inference rests on `markTestRun`, which runs all Test-configuration suites ([build.sbt](../build.sbt) lines 555-557), and on the check log, which was session-only and is not archived.

### A7. Reproduction scripts, agent replay, and a clean-checkout bounded run (demo item 17)

- Reproduction scripts: [scripts/](../scripts/) (`check.sh`, `package.sh`, `plan.sh`, `deploy.sh`, `smoke-test.sh`, `run-bounded-pipeline.sh`, `run-experiment.sh`, `archive-evidence.sh`, `cleanup.sh`).
- Agent replay instructions: [README.md, "Reproducing the agentic workflow"](../README.md#reproducing-the-agentic-workflow), including the bounded reproduction exercise.
- Clean-checkout bounded run: in a fresh clone, `sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun samples"` runs the Hadoop pipeline on the committed samples twice and compares the outputs ([modules/hadoop/src/test/scala/scholarchain/hadoop/pipeline/LocalBoundedRun.scala](../modules/hadoop/src/test/scala/scholarchain/hadoop/pipeline/LocalBoundedRun.scala); [modules/hadoop/README.md](../modules/hadoop/README.md) lines 58-65). **Not replayed in Phase 17.**

### A8. Cleanup or resource inventory (demo item 22)

No offline inventory recorded. The repository holds the cleanup procedure ([docs/runbook.md](runbook.md) section 6; [infra/scripts/cleanup/](../infra/scripts/cleanup/)) and the Phase 15 gate's statement that the stack was torn down with a clean drift check (line 11). It holds no before-and-after resource inventory file.

## Part B. Live segments

Every segment below is **not replayed: needs the live stack**. The stack was torn down after Phase 15 ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) line 11), and Phase 16 stayed offline (Phase 16 human gate, "Scope"). None was replayed for this script. The segments for demo items 11-15 and 19 (B3, B4, B6, B7, B8, B9) also carry the note: **needs a live window or an instructor-accepted substitute: human decision pending**. Bringing the stack up is human-run: a human plans and applies, and a human or deploy-engineer rolls and smoke-tests in `dev` ([docs/runbook.md](runbook.md) sections 0 to 2). The Neptune graph was deleted without a final snapshot and is rebuilt from the load files if needed (Phase 15 gate, "Human decisions"). Graph-dependent questions fail while the Neptune cost gate is off ([records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) open item 2).

| # | Segment | Request or action | Who | Status |
| --- | --- | --- | --- | --- |
| B1 | Health and readiness | `GET https://<api-host>/healthz`, `GET https://<api-host>/readyz` | human | not replayed: needs the live stack (torn down after Phase 15) |
| B2 | Free smoke test | `infra/scripts/smoke/smoke-test.sh --env dev` | deploy-engineer or human | not replayed: needs the live stack (torn down after Phase 15) |
| B3 | A complete user query (demo item 14) | `POST https://<api-host>/v1/query`, then `GET /v1/jobs/{jobId}` and `GET /v1/jobs/{jobId}/result` | human (holds the API key) | not replayed: needs the live stack (torn down after Phase 15). Needs a live window or an instructor-accepted substitute: human decision pending. |
| B4 | Evidence and explanation for that answer (demo item 15) | `GET /v1/evidence/{evidenceId}`, `GET /v1/explain/{queryId}` | human | not replayed: needs the live stack (torn down after Phase 15). Needs a live window or an instructor-accepted substitute: human decision pending. |
| B5 | Claim verification on a live answer (the offline version is A6) | the claim statuses in the B3 result | human | not replayed: needs the live stack (torn down after Phase 15) |
| B6 | Graph query in Neptune (demo item 11) | `GET /v1/graph/nodes/{nodeId}`, `GET /v1/graph/nodes/{nodeId}/neighbors` | human; Neptune must be loaded ([docs/operations/neptune-window-runbook.md](operations/neptune-window-runbook.md) section 5) | not replayed: needs the live stack (torn down after Phase 15). Needs a live window or an instructor-accepted substitute: human decision pending. |
| B7 | DynamoDB query-audit record (demo item 12) | one redacted item, read-only | human | not replayed: needs the live stack (torn down after Phase 15). Needs a live window or an instructor-accepted substitute: human decision pending. |
| B8 | S3 Vectors retrieval with source pointers (demo item 13) | a retrieval through the service | human | not replayed: needs the live stack (torn down after Phase 15). Needs a live window or an instructor-accepted substitute: human decision pending. |
| B9 | Elasticity dashboard and scaling (demo item 19) | the CloudWatch dashboard | human | not replayed: needs the live stack (torn down after Phase 15). Needs a live window or an instructor-accepted substitute: human decision pending. |
| B10 | Cleanup inventory (the offline status is A8) | `scripts/cleanup.sh --env dev --mode list`, redacted | human | not replayed: needs the live stack (torn down after Phase 15) |

The route paths come from `modules/services/src/main/scala` and [modules/services/README.md](../modules/services/README.md). Request and response examples are in that README. Response bodies, timings, and evidence counts for B1 to B10: not recorded.

## Suggested order

A1, A2, A3 (gates and build), A4 (evaluation), A5 (recorded live evidence), A6 (claim verification tests), A7 (reproduction), A8 (cleanup status). Then, only if a human reopens a live window, B1 to B10, ending with B10 and the teardown in [docs/runbook.md](runbook.md) section 6.

Links on this page were checked by hand (manual link check, no tool).
