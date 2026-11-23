---
description: Run the ScholarChain batch pipeline (Hadoop parse, entity resolution, Spark graph build, storage load) on a sample locally, stage by stage, with provenance checks. On an existing EMR cluster agents run only the plan and verify modes of the pipeline scripts, and a human submits.
argument-hint: <local|emr> <dataset-manifest-version> [sample-name] [emr-cluster-id]
disable-model-invocation: true
---

# /run-pipeline

**Responsible agents (in order, each owning its own stage):**

1. `hadoop-engineer`: parse, normalise, MapReduce blocking, and candidate features that produce `MatchCandidate` artifacts.
2. `entity-resolution-engineer`: scoring and match decisions from `MatchCandidate` artifacts.
3. `spark-engineer`: graph construction, analytics, and evidence paths.
4. `storage-engineer`: load into S3, Neptune, DynamoDB, S3 Vectors, and optionally OpenSearch.

The orchestrator invokes each in turn. No agent invokes the next one.

Arguments: `$ARGUMENTS`

## Gates

1. **Inputs pinned.** The dataset manifest version exists in `datasets/dataset-manifest.yaml`, and the git tree is clean.
2. **Per-stage tests.** `sbt check` passes for the tree before any run.
3. **Provenance.** Each stage reports its input URIs and checksums, commit, parameters, output URIs, and record counts (input, output, rejected). The next stage starts only if the previous stage's provenance is complete.
4. **Determinism and invariants.** hadoop-engineer gives a deterministic output check, entity-resolution-engineer a match-policy version and the core `MatchDecision` schema version used, spark-engineer output invariants, and storage-engineer idempotent load counts.
5. **EMR and scale.** EMR runs use only an existing Terraform-provisioned cluster, through `infra/scripts/pipeline/*`. Creating or resizing clusters, or exceeding the documented sample size, needs human approval first (an expensive scale change). Submitting to EMR is human-only for every EMR script, present and future: a human runs it outside Claude Code. Today only `hadoop-engineer` is listed for scripts in that directory: `emr-hadoop-smoke.sh` and `run-bounded-pipeline.sh` (the Hadoop-then-Spark state machine run), modes `plan` and `verify` in both, with `--env dev` or `--env staging` only. The fence requires `--env` and refuses `course`, which a human runs. The entity-resolution, Spark, and storage stages are listed for none: they run locally, and in `emr` mode they stop and report BLOCKED-ON infra-engineer (no script for the stage) or BLOCKED-ON factory-engineer (a script exists but the stage owner is not listed) until a script and fence listing exist.
6. **Storage load is non-destructive.** No truncation or deletion.

## Procedure

1. Confirm gates 1, 2, and 5 with the human if the run is on EMR.
2. For each stage, invoke its owner with the mode, manifest version, sample, and the previous stage's output URIs. Stop the pipeline at the first FAIL and relay the report.
3. Summarise per-stage provenance for the human. Do not alter or reinterpret numbers.
