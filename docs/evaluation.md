# ScholarChain evaluation

Owner: documentation-engineer. This page summarises the accepted Phase 16 evaluation report and points to its evidence. The full report is [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), called **REPORT** below. If this page and REPORT ever disagree, REPORT is the authority. This page adds no new figures. Every number here is copied from REPORT, which cites the frozen file and key behind it.

Acceptance: the Phase 16 human gate ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), called **GATE16**) records "Decision: ACCEPTED WITH OPEN ITEMS" for the report at commit `8e038d3`. This page describes the repository at commit `1782097`.

Related documents: [README.md](../README.md), [docs/deliverables.md](deliverables.md), [docs/version-record.md](version-record.md), [docs/architecture.md](architecture.md), [docs/data-lineage.md](data-lineage.md), [docs/api.md](api.md), [docs/service-limits.md](service-limits.md), [docs/threat-model.md](threat-model.md), [docs/runbook.md](runbook.md), [docs/demo-script.md](demo-script.md), [docs/release-manifest.md](release-manifest.md), and [reports/final-report.md](../reports/final-report.md).

## Evidence locations used on this page

| Short name | Path |
| --- | --- |
| P16 RAW | [experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/) |
| P16 DER | [experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/), mainly [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) |
| P16 manifest | [experiments/manifests/p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json) |
| GATE15 | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) (read only) |
| GATE16 | [docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md) (read only) |

The Phase 16 run reads the earlier Phase 15 experiment runs. Their folders, by experiment:

| Experiment | Manifest | Raw runs | Derived runs |
| --- | --- | --- | --- |
| A, Spark on EMR at minimum capacity | [a-emr-spark-min-capacity-dev.json](../experiments/manifests/a-emr-spark-min-capacity-dev.json) | [20261125T133705Z-9a3987](../experiments/results/raw/a-emr-spark-min-capacity-dev/20261125T133705Z-9a3987/), [20261125T154432Z-5ba77d](../experiments/results/raw/a-emr-spark-min-capacity-dev/20261125T154432Z-5ba77d/), [20261125T225339Z-d2d87a-rr1](../experiments/results/raw/a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1/) | [20261125T133705Z-9a3987](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T133705Z-9a3987/), [20261125T154432Z-5ba77d](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T154432Z-5ba77d/), [20261125T225339Z-d2d87a-rr1](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1/) |
| B version 1, EMR scale-out | [b-emr-spark-scaleout-dev.json](../experiments/manifests/b-emr-spark-scaleout-dev.json) | [20261125T221413Z-8fc3d7](../experiments/results/raw/b-emr-spark-scaleout-dev/20261125T221413Z-8fc3d7/) | [20261125T221413Z-8fc3d7](../experiments/results/derived/b-emr-spark-scaleout-dev/20261125T221413Z-8fc3d7/) |
| B version 2, EMR scale-out | same manifest | not in the repository (held outside it; quoted in GATE15 only) | not in the repository |
| D1, query load on one task | [d1-query-load-1task-dev.json](../experiments/manifests/d1-query-load-1task-dev.json) | [20261126T135950Z-749c1c](../experiments/results/raw/d1-query-load-1task-dev/20261126T135950Z-749c1c/), [20261126T141634Z-da4249](../experiments/results/raw/d1-query-load-1task-dev/20261126T141634Z-da4249/) | [20261126T135950Z-749c1c](../experiments/results/derived/d1-query-load-1task-dev/20261126T135950Z-749c1c/), [20261126T141634Z-da4249](../experiments/results/derived/d1-query-load-1task-dev/20261126T141634Z-da4249/) |
| D2, service scaling observation | [d2-scaling-observation-dev.json](../experiments/manifests/d2-scaling-observation-dev.json) | [20261126T152945Z-43d081](../experiments/results/raw/d2-scaling-observation-dev/20261126T152945Z-43d081/), [20261126T164855Z-0c9747](../experiments/results/raw/d2-scaling-observation-dev/20261126T164855Z-0c9747/) | [20261126T152945Z-43d081](../experiments/results/derived/d2-scaling-observation-dev/20261126T152945Z-43d081/), [20261126T164855Z-0c9747](../experiments/results/derived/d2-scaling-observation-dev/20261126T164855Z-0c9747/) |
| E, retrieval modes | [e-retrieval-modes-dev.json](../experiments/manifests/e-retrieval-modes-dev.json) | probe [20261128T210849Z-cbd74e](../experiments/results/raw/e-retrieval-modes-dev/20261128T210849Z-cbd74e/), [20261128T211227Z-abd8b1](../experiments/results/raw/e-retrieval-modes-dev/20261128T211227Z-abd8b1/), [20261128T212103Z-0f868b](../experiments/results/raw/e-retrieval-modes-dev/20261128T212103Z-0f868b/) | probe [20261128T210849Z-cbd74e](../experiments/results/derived/e-retrieval-modes-dev/20261128T210849Z-cbd74e/), [20261128T211227Z-abd8b1](../experiments/results/derived/e-retrieval-modes-dev/20261128T211227Z-abd8b1/), [20261128T212103Z-0f868b](../experiments/results/derived/e-retrieval-modes-dev/20261128T212103Z-0f868b/) |
| F, task stop and recovery | [f-task-recovery-dev.json](../experiments/manifests/f-task-recovery-dev.json) | [20261126T143417Z-5e4f7b](../experiments/results/raw/f-task-recovery-dev/20261126T143417Z-5e4f7b/), [20261126T150123Z-04700a](../experiments/results/raw/f-task-recovery-dev/20261126T150123Z-04700a/) | [20261126T143417Z-5e4f7b](../experiments/results/derived/f-task-recovery-dev/20261126T143417Z-5e4f7b/), [20261126T150123Z-04700a](../experiments/results/derived/f-task-recovery-dev/20261126T150123Z-04700a/) |
| H, Hadoop local export | [h-hadoop-local-export.json](../experiments/manifests/h-hadoop-local-export.json) | [20261125T140351Z-e8e736](../experiments/results/raw/h-hadoop-local-export/20261125T140351Z-e8e736/) | [20261125T140351Z-e8e736](../experiments/results/derived/h-hadoop-local-export/20261125T140351Z-e8e736/) |
| C, batch ingestion | none. GATE15 records that C was replaced by the Phase 8 batch-ingestion evidence, an instructor-approved deviation ([docs/agent-runs/phase-08/vector-ingestion-evidence.md](agent-runs/phase-08/vector-ingestion-evidence.md)) | none | none |

## 1. Methods

- **Offline evaluation over archived evidence.** The cloud stack was already torn down after the Phase 15 Saturday window (GATE15, "Overview": "The cloud stack was torn down after the Saturday window (S7, clean drift check)"). The P16 manifest's `resource_limits` set cloud cost 0 USD, 0 paid model queries, and no network (REPORT section 1). GATE16 "Scope" says: "No AWS, no credentials, no paid model queries, no new live window (stack torn down; cost cap)."
- **Run.** Run ID `20261130T015925Z-cee40b`, produced by `experiments/evaluation/p16/run.py all`. All seven groups have status `ok`. Total wall time was 1.575 s (REPORT section 1, from P16 RAW `index.json` and `run-meta.json`). The exit code of `run.py all` is not recorded in any frozen output. REPORT records exit 0 as the orchestrator's statement of the human's report.
- **Commits.** Scripts and manifest `d16cb84`, approval `0b2ad67` (the HEAD the run executed at), frozen results `a692f45`, report `8e038d3` (GATE16 header; REPORT section 1).
- **Seeds.** Master seed 1616, group seeds 1617 to 1623, rating seed 1656 (REPORT section 1).
- **Seven groups** (REPORT section 1, from the course specification):
  1. Entity resolution: an independent join of human labels to decisions on the held-out split, with Wilson 95% intervals.
  2. Graph correctness: a full scan of the Neptune load CSVs, an input held outside the repository and pinned by a keyed hash.
  3. Retrieval: the E benchmark with recall@10, MRR, nDCG@10 and precision@10, and a seeded bootstrap 95% CI over questions.
  4. Answer quality: claims and cited evidence parsed from the D1 results, with identifiers and numbers checked against the load CSVs.
  5. Performance and elasticity: D1 nearest-rank percentiles, plus figures harvested from the committed derived `summary.json` files of A, B version 1, D1, D2, F and H.
  6. Agentic factory: keyword counts over git-tracked files under `docs/agent-runs/**`, labelled approximate.
  7. Reproducibility: `sbt check` on `git archive HEAD`, regeneration of the committed derived folders, a determinism comparison of two stages, and an identifier scan.
- **Tags.** Every figure in the raw JSON is tagged **measured**, **computed offline**, or **not measurable now** (REPORT section 2, which has the per-metric status table).

### Human decisions recorded in GATE16 ("Human decisions")

- "No paid LLM judge; contradiction rate and abstention quality are not measured."
- "D1 is one question asked 136 times; latency uncertainty is the run-to-run spread; claim support is per answer."
- "Bucket names are read in memory only; prep-dir inputs are pinned by keyed hash."
- "H rerun cut; group 6 first-pass acceptance, severity counts and refusal counts cut as unreliable."
- "B version 2 is cited only as quoted in the Phase 15 gate."
- "I ran step 5 (needs the redaction key) and made every commit." (Step 5 is the `run.py all` step in the manifest's `run_steps`; REPORT section 8.)

### Phase 16 gate verdicts (GATE16, "Gate")

| Gate bullet (course spec lines 2136-2139) | Verdict |
| --- | --- |
| 1. Evaluation data not generated by the same prompt without independent review | PARTLY MET. E labels and entity-resolution labels met. Group 4 claim support is measured against the system's own verifier, and those statuses have no independent review. |
| 2. Questions and labels versioned | MET |
| 3. Measured facts separate from interpretation | MET |
| 4. Negative results remain | MET (17 listed) |

Evidence: GATE16 "Gate"; the reasoning per bullet is in REPORT section 1.

## 2. Result tables

Each table is copied from REPORT section 3 and carries its own evidence line. A blank cell is never filled with an estimate. Where REPORT says "not quoted", "n/a" or "not estimable", so does this page.

### 2.1 Group 1: entity resolution (held-out split)

Evidence: P16 RAW [g1-entity-resolution.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g1-entity-resolution.json) `held_out_results` and [g1-per-row.csv](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g1-per-row.csv); P16 DER [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) "Group 1"; manifest [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json); REPORT section 3.1.

| kind | path | labelled | precision | precision 95% | recall | recall 95% | F1 | coverage |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| researcher-identity | all | 104 | 0.9091 | [0.7884, 0.9641] | 0.8696 | [0.7433, 0.9388] | 0.8889 | 0.7404 |
| researcher-identity | deterministic-bibliographic | 39 | 1 | not quoted | 1 | not quoted | 1 | 1 |
| researcher-identity | exact-id | 17 | 1 | not quoted | 1 | not quoted | 1 | 0.8235 |
| researcher-identity | llm-adjudicated | 10 | n/a | n/a | 0 | [0, 0.5615] | n/a | 0 |
| researcher-identity | probabilistic | 38 | 0.6 | [0.3127, 0.8318] | 0.6667 | [0.3542, 0.8794] | 0.6316 | 0.6316 |
| work | all | 41 | 1 | [0.7575, 1] | 0.6 | [0.3866, 0.7812] | 0.75 | 0.7561 |
| work | deterministic-bibliographic | 16 | 1 | not quoted | 1 | not quoted | 1 | 0.9375 |
| work | exact-id | 18 | 1 | not quoted | 0.3333 | not quoted | 0.5 | 0.5 |
| work | llm-adjudicated | 0 | n/a | n/a | n/a | n/a | n/a | n/a |
| work | probabilistic | 7 | n/a | n/a | n/a | n/a | n/a | 1 |

- "Not quoted": the intervals on the exact-id and deterministic-bibliographic paths are degenerate, because the labeler saw the shared identifier on those paths (REPORT section 3.1).
- The LLM-adjudicated path used a "fake deterministic adjudicator; not a real LLM result" (REPORT section 3.1).
- Population figures (9269646 researcher-identity decisions, all-path coverage 0.943153, and so on) and silver blocking recall (0.7272 over 744068 silver pairs) are in REPORT section 3.1.

### 2.2 Group 2: graph correctness (input held outside the repository)

Evidence: P16 RAW [g2-graph.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g2-graph.json); P16 DER [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) "Group 2"; manifest [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json); REPORT section 3.2.

| Check | Result |
| --- | --- |
| Nodes and edges read against the load report | 14464 nodes and 53976 edges, both matching the written-counter totals, 0 rejected |
| Referential integrity | dangling start 0, dangling end 0, integrity rate 1.0 |
| Duplicates (node IDs, edge IDs, edge tuples, undirected coauthor edges, malformed node IDs) | 0 in every category |
| Orphan nodes, per label | 0 for every label |
| Coauthor-edge support | 17763 of 17763 supported, rate 1.0, Wilson 95% [0.999784, 1.0] |
| Provenance audit (a mapping check, not a trace to source records) | 30 of 30 researcher nodes and 30 of 30 coauthor edges sampled pass; format-only checks pass on the rest |
| Small-graph algorithm tests mapped by keyword | k-core 6/6, bridge 2/2, community 4/4, path 4/4, component 3/3, degree 3/3 passed. No test is dedicated to degree. |

### 2.3 Group 3: retrieval (E benchmark, headline run `20261128T211227Z-abd8b1`)

Evidence: P16 RAW [g3-retrieval.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g3-retrieval.json) `per_run`; P16 DER [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) "Group 3"; E raw [20261128T211227Z-abd8b1](../experiments/results/raw/e-retrieval-modes-dev/20261128T211227Z-abd8b1/) and [20261128T212103Z-0f868b](../experiments/results/raw/e-retrieval-modes-dev/20261128T212103Z-0f868b/); E derived [20261128T211227Z-abd8b1](../experiments/results/derived/e-retrieval-modes-dev/20261128T211227Z-abd8b1/) and [20261128T212103Z-0f868b](../experiments/results/derived/e-retrieval-modes-dev/20261128T212103Z-0f868b/); manifests [e-retrieval-modes-dev.json](../experiments/manifests/e-retrieval-modes-dev.json) and [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json); benchmark [experiments/retrieval-modes/benchmark-v1.json](../experiments/retrieval-modes/benchmark-v1.json); REPORT section 3.3.

All-question means, with 95% bootstrap CIs over questions:

| mode | recall@10 | MRR | nDCG@10 | precision@10 (labels_complete, n=14) |
| --- | --- | --- | --- | --- |
| fused_rrf (n=23) | 0.591 [0.4653, 0.7076] | 0.8234 [0.6884, 0.942] | 0.6498 [0.5322, 0.7541] | 0.55 [0.5214, 0.5857] |
| graph_only (n=16) | 0.8842 [0.7682, 0.9896] | 1 [1, 1] | 0.9786 [0.9359, 1] | 0.8143 [0.7429, 0.8857] |
| vector_only (n=23) | 0.2298 [0.1036, 0.3702] | 0.2826 [0.1436, 0.4391] | 0.2061 [0.08148, 0.3506] | 0.07857 [0.03571, 0.1286] |

- The second headline run, `20261128T212103Z-0f868b`, has the same means; only the bootstrap CI endpoints differ (REPORT section 3.3). The probe `20261128T210849Z-cbd74e` is excluded by the manifest.
- The E reproduction verdict is REPRODUCIBLE over 9 comparisons: [reproduction-20261128T211227Z-abd8b1-20261128T212103Z-0f868b.json](../experiments/results/derived/e-retrieval-modes-dev/20261128T212103Z-0f868b/reproduction-20261128T211227Z-abd8b1-20261128T212103Z-0f868b.json).
- Graph-only and fused are scored on different question sets (n = 16 versus 23), so their all-question means are not a like-for-like comparison (REPORT section 4).
- Per-group figures (collaborator and non_collaborator) are in REPORT section 3.3 and DER `tables.md`. Precision@10 is not measurable now for the non_collaborator group, because no labels_complete row exists.

### 2.4 Group 4: answer quality (D1; the answer is the unit)

Evidence: P16 RAW [g4-answers.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g4-answers.json) `per_run`; P16 DER [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) "Group 4"; D1 raw [20261126T135950Z-749c1c](../experiments/results/raw/d1-query-load-1task-dev/20261126T135950Z-749c1c/) and [20261126T141634Z-da4249](../experiments/results/raw/d1-query-load-1task-dev/20261126T141634Z-da4249/); manifests [d1-query-load-1task-dev.json](../experiments/manifests/d1-query-load-1task-dev.json) and [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json); REPORT section 3.4.

| run | requests | answered | abandoned (throttled) | all claims verified | no claim verified | mean per-answer support | claims | distinct claim IDs | pooled claim support | abstentions |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 20261126T135950Z-749c1c | 66 | 60 | 6 | 37 | 20 | 0.649123 | 94 | 8 | 0.776596 | 5 (PLAN_INVALID 3, NO_VERIFIED_CLAIMS 2) |
| 20261126T141634Z-da4249 | 70 | 60 | 10 | 32 | 24 | 0.571429 | 89 | 4 | 0.719101 | 6 (PLAN_INVALID 4, NO_VERIFIED_CLAIMS 2) |

- Identifier accuracy: 94 of 94 and 89 of 89 cited IDs found in the node CSVs. Numerical accuracy: 146 of 146 and 128 of 128 checkable numbers match. Both are counted over repeated answers, and no distinct count is recorded (REPORT sections 3.4 and 6).
- "The verifier statuses are the system's own; claim support rate measures agreement with its verifier, not with an independent judge" (REPORT section 1, quoting `g4-answers.json`).
- Distinct questions: 1 in each run. All 136 requests asked question_index 0 (REPORT section 3.4).
- The human rating sheet, [experiments/evaluation/p16/human-rating-sheet.csv](../experiments/evaluation/p16/human-rating-sheet.csv), holds 20 items with every rating blank. Its rubric, [human-rating-rubric.md](../experiments/evaluation/p16/human-rating-rubric.md), states that the 20 rows hold only 5 distinct answer texts.
- The 37-question live answer mode: "not run: cost cap". Its cost figures are an estimate (REPORT section 3.4).

### 2.5 Group 5: performance and elasticity

D1 latency per concurrency level, answered requests only, nearest rank, in ms. Evidence: P16 RAW [g5-performance.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g5-performance.json) `d1_offline.levels`; P16 DER [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) "Group 5"; D1 raw [20261126T135950Z-749c1c](../experiments/results/raw/d1-query-load-1task-dev/20261126T135950Z-749c1c/) and [20261126T141634Z-da4249](../experiments/results/raw/d1-query-load-1task-dev/20261126T141634Z-da4249/); D1 derived [20261126T135950Z-749c1c](../experiments/results/derived/d1-query-load-1task-dev/20261126T135950Z-749c1c/) and [20261126T141634Z-da4249](../experiments/results/derived/d1-query-load-1task-dev/20261126T141634Z-da4249/); manifests [d1-query-load-1task-dev.json](../experiments/manifests/d1-query-load-1task-dev.json) and [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json); REPORT section 3.5.

| level | answered (run 1 / run 2) | p50 run 1 | p50 run 2 | p50 spread | p95 run 1 | p95 run 2 | p95 spread | p99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | 15 / 15 | 11485.2 | 9419.2 | 2066 | 15920.0 | 15898.5 | 21.5 | not estimable |
| 4 | 15 / 15 | 9426.6 | 9512.7 | 86.1 | 17984.8 | 13581.2 | 4404 | not estimable |
| 16 | 15 / 15 | 22267.3 | 26186.2 | 3919 | 39195.7 | 43127.5 | 3932 | not estimable |
| 64 | 15 / 15 | 26157.7 | 19968.4 | 6189 | 45146.2 | 43048.4 | 2098 | not estimable |

D1 throughput and throttling per level (run 1 / run 2). Evidence: P16 RAW [g5-performance.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g5-performance.json) `measured_from_derived`, set D1, and [g5-measured.csv](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g5-measured.csv); D1 derived folders as above; manifest [d1-query-load-1task-dev.json](../experiments/manifests/d1-query-load-1task-dev.json); REPORT section 3.5.

| level | attempts | throttled | throttled fraction | answered rps | error rate |
| --- | --- | --- | --- | --- | --- |
| 1 | 15 / 15 | 0 / 0 | 0.0 / 0.0 | 0.0872 / 0.0907 | 0.0 / 0.0 |
| 4 | 15 / 15 | 0 / 0 | 0.0 / 0.0 | 0.3281 / 0.3252 | 0.0 / 0.0 |
| 16 | 16 / 16 | 1 / 1 | 0.0625 / 0.0625 | 0.3662 / 0.3324 | 0.0 / 0.0 |
| 64 | 20 / 24 | 5 / 9 | 0.25 / 0.375 | 0.3279 / 0.3434 | 0.0 / 0.0 |

F, task stop and recovery, n = 3 stops per run. Evidence: P16 RAW [g5-performance.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g5-performance.json) `measured_from_derived`, set F; F raw [20261126T143417Z-5e4f7b](../experiments/results/raw/f-task-recovery-dev/20261126T143417Z-5e4f7b/) and [20261126T150123Z-04700a](../experiments/results/raw/f-task-recovery-dev/20261126T150123Z-04700a/); F derived [20261126T143417Z-5e4f7b](../experiments/results/derived/f-task-recovery-dev/20261126T143417Z-5e4f7b/) and [20261126T150123Z-04700a](../experiments/results/derived/f-task-recovery-dev/20261126T150123Z-04700a/); manifest [f-task-recovery-dev.json](../experiments/manifests/f-task-recovery-dev.json); REPORT section 3.5.

| run | stop to healthy, mean s (min-max) | outage by probes, mean s (min-max) |
| --- | --- | --- |
| 20261126T143417Z-5e4f7b | 28.8 (21.904-33.132) | 2.4 (1.211-3.453) |
| 20261126T150123Z-04700a | 36.5 (28.529-49.791) | 3.0 (1.299-4.48) |

Scaling and cluster runs. Evidence: P16 RAW [g5-performance.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g5-performance.json) `measured_from_derived` and `quoted`; the raw and derived folders and manifests for A, B version 1, D2 and H in the table at the top of this page; REPORT section 3.5.

| Run | Recorded figures |
| --- | --- |
| D2, both runs | `scale_out_observed` false, `max_desired` 1, `max_running` 1; scale-out delay null |
| A `20261125T225339Z-d2d87a-rr1` | cluster wall 6120.6 s, runtime sum 3494.2 s, 5 rounds with runtime ratio versus Phase 6 between 0.949 and 0.964, 0 stage reattempts; cost 2.202 USD against a 4.0 ceiling (an estimate) |
| A `20261125T133705Z-9a3987`, `20261125T154432Z-5ba77d` | runtime sum 0, step duration sum 0; cluster wall 41.4 s and 685.0 s |
| B version 1 `20261125T221413Z-8fc3d7` | runtime sum 0, step duration sum 0, cluster wall 483.1 s, no scale-out; cost 0.177 USD against a 5.5 ceiling (an estimate) |
| H `20261125T140351Z-e8e736` | wall 5132.4 s, run-1 versus run-2 checksums differing 0, rejected lines 0 |
| C substitute (Phase 8 evidence) | `documentsPerSecond` 5.421404617630524 (elapsed 36.890808583 s) and 5.297578553336217 (elapsed 1213.573321334 s), quoted from [docs/agent-runs/phase-08/vector-ingestion-evidence.md](agent-runs/phase-08/vector-ingestion-evidence.md) |

**B version 2 scaling, quoted only as GATE15 records it.** The evidence is held outside the repository and is not published. GATE15, "Results" item 1, quotes run `20261128T061526Z-4cf5c1`: "cycle 1 scale-out request at 58.5 s and ready at 214.2 s after the first pending container, scale-in request 13.9 s and release 188.4 s; cycle 2 scale-out request 28.6 s, ready 177.5 s, scale-in request 0.3 s, release 694.5 s (flagged: not a clean delay measurement); cycle 3 request at 58.7 s with no instance." For run `20261127T163210Z-011ff4` it quotes: "five scale-out requests, none fulfilled (59 RunInstances refusals, Client.VcpuLimitExceeded, 24 vCPU limit; quota-notes.txt), initial scale-in observed." There is no raw or derived folder for B version 2 in this repository.

**Cost.** Console totals as reported by the human in GATE15, "Results" item 4: "AWS 21.58 USD (forecast 22.30), Anthropic API 2.33 USD, Voyage 0 USD ... Total about 23.91 USD." Every per-experiment USD figure is a derivation estimate, not a bill (REPORT section 3.5).

### 2.6 Group 6: agentic factory (approximate)

Evidence: P16 RAW [g6-factory.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g6-factory.json) and [g6-hand-check-sample.csv](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g6-hand-check-sample.csv); P16 DER [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) "Group 6"; manifest [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json); REPORT section 3.6.

| Count (keyword match over git-tracked `docs/agent-runs/**`) | Total |
| --- | --- |
| BLOCKED-ON lines | 8 |
| Non-none MANUAL ACTION REQUIRED lines | 41 |
| Repair files | 18 (11 of them in phase-05) |
| Commits by phase label | 48 |

- These are lower bounds on self-reported text. First-pass acceptance, reviewer findings by severity, and refusal counts were cut as unreliable by keyword (REPORT section 3.6; GATE16 "Human decisions").
- The 10-item hand-check sample is listed, but no hand-check verdicts are recorded in it.

### 2.7 Group 7: reproducibility

Evidence: P16 RAW [g7-reproducibility.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json), [determinism.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/determinism.json), [scan.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/scan.json) and [SHA256SUMS](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/SHA256SUMS); P16 DER [provenance.json](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/provenance.json) and [tables.md](../experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/tables.md) "Group 7"; manifest [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json); REPORT sections 3.7 and 8.

| Check | Result |
| --- | --- |
| Clean-checkout `sbt check` on `git archive HEAD` (HEAD = `0b2ad67`), run once | exit 0, 2494 tests, 0 failed. The sbt summary itself is held outside the repository. |
| Per module, passed / ignored | core 640/0, entity-resolution 153/0, hadoop 361/0, rag 465/0, services 137/0, spark 71/0, storage 428/0, tests 239/0 |
| sbt totals line for hadoop | passed 360, skipped 1, total 361 (see open item 5) |
| Regeneration of the 14 committed derived folders | each exit 0. Data files byte-identical. `summary.json` and `tables.md` identical after masking. `provenance.json` differs in all 14. |
| E reproduction | REPRODUCIBLE, regenerated and committed |
| `publish_raw.py --check-derived` | exit 0 |
| Determinism of the Phase 16 run (two stages) | 11 of 11 files identical, BYTE-IDENTICAL (`run-meta.json` excluded) |
| Identifier scan | 12 files, 12 rules, 0 findings in both stages |
| Older manifests (A, H, D1, D2, F) under `scripts/run-experiment.sh --mode check` at HEAD | refused (reported, not run) |

## 3. Plots

No plot recorded. The repository holds only placeholder files named `*.png.skipped`, for example [experiments/results/derived/d1-query-load-1task-dev/20261126T135950Z-749c1c/latency.png.skipped](../experiments/results/derived/d1-query-load-1task-dev/20261126T135950Z-749c1c/latency.png.skipped). P16 RAW `g7-reproducibility.json` `regeneration.plots` records "plots are .png.skipped placeholders ... (no plotting library was used)" (REPORT section 2, group 7). Placeholders exist under the derived folders of A (3 runs), B version 1, D1 (2 runs) and D2 (2 runs) (`git ls-files`). This page generates no plot.

## 4. Uncertainty

- **Entity resolution.** Wilson 95% intervals on the held-out split. Intervals on the exact-id and deterministic-bibliographic paths are not quoted, because they are degenerate (REPORT section 3.1).
- **Retrieval.** Seeded bootstrap 95% CIs resampling questions. The two headline E runs have byte-identical per-question CSVs, so per-question run deltas are 0 by construction and do not measure run-to-run variability (REPORT sections 3.3 and 6).
- **Latency.** The run-to-run spread (max minus min over the two D1 runs) of each nearest-rank percentile, with no resampling interval. Resampling by question is impossible, because all 136 requests asked one question. p99 is not estimable: 30 answered requests per level over both runs, fewer than 100 (REPORT section 3.5). GATE16 records this as a human decision.
- **Answer quality.** Per-answer claim support on one repeated question. The pooled rates rest on 8 and 4 distinct claim IDs (REPORT section 6).
- **Graph.** Coauthor-edge support has a Wilson 95% interval [0.999784, 1.0] (REPORT section 3.2).
- **Costs.** Per-experiment costs are derivation estimates. Only the GATE15 console totals are bills as reported by the human (REPORT section 6).
- **Clock skew** between the runner and AWS was not measured (GATE15 "Results" item 2; REPORT section 6).

## 5. Negative results

REPORT section 5 lists 17 negative results. GATE16 accepts them as kept ("Negative results remain: MET (17 listed)"). In short:

1. Probabilistic-path researcher-identity precision 0.6 (95% [0.3127, 0.8318]), n = 38.
2. Work recall 0.60 (95% [0.3866, 0.7812]). 8 same-work pairs were decided CONFLICT on the exact-id path. The Phase 5 gate attributes them to works with two DOIs ([docs/agent-runs/phase-05/human-gate.md](agent-runs/phase-05/human-gate.md) line 32).
3. The LLM-adjudicated path has no real result (fake client; 10 of 10 held-out rows UNRESOLVED).
4. Silver blocking recall 0.7272, with 192782 of 203017 missed pairs lost to oversize blocks.
5. Vector-only retrieval is weak (all-question MRR 0.2826, recall@10 0.2298).
6. D1 is throttled at concurrency 16 and 64.
7. Answers abstain (5 and 6 of 60), and 20 and 24 answers had no verified claim.
8. B version 1 failed ("AddInstanceFleet target must exceed 0", GATE15 "Results" item 5).
9. A attempts 1 and 2 did no step work.
10. B version 2 run 1 never scaled out because of the 24 vCPU quota (quoted from GATE15).
11. B version 2 run 2 round r2f failed after 410 s with 26 task failures, cause not investigated (quoted from GATE15).
12. D2 observed no scale-out in either run.
13. A live demo query returned WORKFLOW_DEADLINE_EXCEEDED (HTTP 504), quoted from GATE15. The record is outside the repository.
14. p99 is not estimable at any level.
15. Coauthor-edge and supporting-publication validity have no checkable pairs.
16. Plots are not regenerable, and older manifests refuse `--mode check` at HEAD.
17. `provenance.json` differs on regeneration in all 14 runs.

## 6. Threats to validity

From REPORT section 6, which gives the source key for each:

- D1 is one question asked 136 times, so answer quality is repeat variability on one question, not coverage across questions. The 20-row rating sample holds 5 distinct answer texts.
- Pooled claim support rests on a handful of distinct claims (8 and 4), not on 94 or 89 independent ones.
- The verifier judges itself. No paid LLM judge was used (GATE16 human decision), and the human rating sheet is blank.
- Entity resolution has one labeler, so no inter-rater agreement. The labeler saw the shared identifier on the exact-id and deterministic paths. Sample sizes on the probabilistic path are small. The LLM path used a fake client. Recall is measured only over pairs that blocking produced, and only unweighted row metrics are reported.
- The graph inputs are held outside the repository and pinned by a keyed hash. The provenance audit is a mapping check, not a trace to source records. Full-graph degree, component and coreness values were not recomputed, and degree is covered only incidentally by tests.
- Retrieval: reciprocal-rank fusion in the harness, oracle graph seeds, circular collaborator labels (so graph-only on collaborator questions is a correctness check, not comparative evidence), and a community index that fell back to `researcher-profile-v1`. The benchmark status still reads DRAFT and has one human review without double annotation.
- Factory counts are approximate lower bounds, and several subagent reports are not recoverable (GATE15 open item 3).
- The hadoop per-module summary and the sbt totals line disagree by one skipped test.
- Costs are estimates except the human-reported console totals.
- B version 2 is cited only as quoted in GATE15. Clock skew was not measured.
- Phase labels on commits can be wrong. GATE15 notes that the E commits carry a phase 16 label.

The figures that are missing, and why, are listed in REPORT section 7.

## 7. Open items carried from the Phase 16 gate

All ten items from [GATE16, "Open items"](agent-runs/phase-16/human-gate.md), worded as the gate words them:

1. "benchmark-v1.json status still reads DRAFT although it records one human review (2026-11-27); not double-annotated."
2. "Human rating sheet blank (20 rows, 5 distinct answers)."
3. "Answer mode on the 37 questions never ran; cost cap."
4. "Pooled claim support rests on 8 and 4 distinct claim IDs; distinct cited IDs and numbers not recorded."
5. "Hadoop per-module summary 361/0 versus sbt totals 360 passed, 1 skipped."
6. "Stratum-weighted ER metrics not recomputed (Phase 5 gate has work recall 0.78)."
7. "provenance.json differs on regeneration in all 14 runs (commit line and hashes only, per the orchestrator's diff of one run)."
8. "Scan literals do not cover s3vectors:// hosts or short names (N4)."
9. "Items carried from Phase 15: B version 2 raw not published, clock skew not measured, no real LLM adjudication, round r2f not investigated, unrecovered earlier subagent reports." (These are open items 1, 2, 5, 9 and 3 in [GATE15](agent-runs/phase-15/human-gate.md), "Open items".)
10. "The report (8e038d3) says docs/agent-runs/phase-16/ does not exist; that was true at acceptance and this record was added afterwards." REPORT section 1 still contains that sentence, and the folder [docs/agent-runs/phase-16/](agent-runs/phase-16/) exists at commit `1782097`.

GATE16 "Process notes" also record rule slips during the Phase 16 work: raw rows from the Neptune load CSVs, including a bucket name, were printed to an agent terminal and never written to a file; metric rows from `g5-measured.csv` were printed once; and the orchestrator printed one D1 answer record. The gate states that scans of the results, report and record folders are clean, and that the code-reviewer approvals and the provenance diff have no file other than the agent reports.

## 8. How to regenerate

The steps are in the P16 manifest `run_steps` and are listed in REPORT section 8. Steps 1 to 4 are Python helpers under `experiments/evaluation/p16/`. Step 5 (`run.py all`) is human-run only, because it reads the data-root redaction key and the input held outside the repository (GATE16: "I ran step 5"). None of these steps was replayed for this page. Under the same commit and inputs, a rerun must be byte-identical except for `run-meta.json` (REPORT section 8).

Links on this page were checked by hand (manual link check, no tool).
