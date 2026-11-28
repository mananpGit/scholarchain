# Saturday window runbook (dev): experiment E and a rough demo

**A human performs every step in this runbook. Agents perform none of them**: no commit, plan,
apply, image push, roll, upload, load, Session Manager session, probe, experiment run, demo
request, publish, or teardown. `terraform apply` is human-only and happens outside Claude Code.
EMR is not used in this window. D2b is out of scope.

Scope: one same-day window against the dev runtime stack. In this window the human turns on NAT,
the service, ingress, Neptune and the loader host, loads the graph, runs the first live probe,
then the two E runs, and a rough demo, and then turns everything back off. **The runbook ends
with the full teardown (S7).** Neptune never runs overnight.

Sources (read-only):

- Plan expectations for every apply: the runtime README,
  [`infra/terraform/runtime/README.md`](../../infra/terraform/runtime/README.md), subsection
  "Saturday window applies, dev", **README rows S1-S7** and their notes (written by
  infra-engineer). This runbook quotes the counts only for convenience. If the README and this
  runbook disagree, follow the README and ask infra-engineer. One narrow exception: for `run.py`
  exit codes, the S3.3 table in this runbook is authoritative. Plan counts and tfvars still defer
  to the README.
- **Every plan count in this runbook and in the README comes from the Terraform source, not from a
  real plan.** The human's plan is the authority. If it differs, stop and report before
  applying.
- Start state the README assumes: Friday's P15-i or P15-ii and P11 are applied, so NAT, the
  service, ingress, Neptune, the loader host and EMR are off, and `image_tag`,
  `create_emr_bucket = true`, `ecs_service_max_capacity = 1` and `ecs_cpu_target_percent = 60`
  are kept. If the real start state differs, the counts below do not hold.
- Graph load: [Neptune window runbook](./neptune-window-runbook.md), section 5 (loader host,
  upload, load jobs, counts) and section 9 (rollback or abort).
- Experiment E: [`experiments/manifests/e-retrieval-modes-dev.json`](../../experiments/manifests/e-retrieval-modes-dev.json),
  [`experiments/retrieval-modes/run.py`](../../experiments/retrieval-modes/run.py) (docstring and
  exit codes),
  [`experiments/analysis/derive_retrieval_modes.py`](../../experiments/analysis/derive_retrieval_modes.py),
  and [`scripts/run-experiment.sh`](../../scripts/run-experiment.sh) (the approved runner).
- API: [`modules/services/README.md`](../../modules/services/README.md) and its examples
  `query-request.json` and `sync-answer.json` under `modules/services/src/test/resources/examples/`.
  Also [`scripts/smoke-test.sh`](../../scripts/smoke-test.sh) (header).

Placeholders: `<profile>` is the human's AWS profile. `<base-url>` is the dev API base URL, read
by the human from Terraform output. `<HEAD>` is the commit the image is built at. `<data root>`
is the runner's data root outside the repository (default `~/scholarchain-data`,
`scripts/run-experiment.sh`). `<vector-bucket>` is the dev vector bucket. No real value of any
placeholder belongs in this file, in notes, or in a terminal transcript that is kept.

Counts are add / change / destroy, as plan.sh summarises them. † means the known perpetual
task-definition replacement may also appear and is not in the count (README "Known issue:
perpetual task-definition replacement").

Order: S0 (preconditions) -> S1 -> S2 -> S3 -> S4 -> S5 -> S7. S6 was dropped (human decision,
round 3). The number is kept so that references stay stable. Every step has a stop rule.
**Any stop after the S1 apply jumps to [Teardown on abort](#teardown-on-abort) (S7).**

## S0. Preconditions (before S1, human)

S0 is not one of the S1-S7 applies. It is the manifest's own gate, collected here so that S3 and
S4 cannot fail on it in the middle of the window.

**S0.1** GO/NO-GO (a decision rule, not a step): start S1 only if S1 to S7 fit in the same day.
Otherwise do not turn anything on that day (the same rule as the Neptune window runbook,
step 4.1).

**S0.2** Manifest and benchmark filled. These are E manifest `preconditions` and `stopping_rule`.
`run.py` refuses with exit 3 if any of them is missing:

- `experiments/retrieval-modes/benchmark-v1.json`: the `review` block (`reviewed_by`,
  `reviewed_on`, `method`) is filled by the human after reviewing the labels.
- `parameters.question_set_sha256` holds the sha256 of the committed `benchmark-v1.json`. It is
  `null` in the manifest today.
- `resource_limits.est_embedding_cost_cap_usd` and `resource_limits.est_aws_cost_cap_usd` are
  filled from the Voyage and AWS price lists. Both are `null` today.

**S0.3** Content commit (human; the first half of manifest operator step "0 content and
approval"). It holds the manifest, `run.py` (executable, with the `--probe-only` mode that S3
uses), `selftest.py`, `benchmark-v1.json` and `derive_retrieval_modes.py`. The approval block
stays `approved: false` in this commit.

**S0.4** Offline checks (no network), run **between the content commit (S0.3) and the approval
commit (S0.4a)**. These are the manifest steps "pre-approval validation" and "offline
self-test". `validate_manifest.py` requires `approval.approved` to be `false`
(`experiments/collectors/validate_manifest.py:97-98`), so it fails once the approval commit
exists. Run it before that commit, not after.

```
python3 -I experiments/collectors/validate_manifest.py experiments/manifests/e-retrieval-modes-dev.json
python3 -I experiments/retrieval-modes/run.py --manifest experiments/manifests/e-retrieval-modes-dev.json --validate-only
python3 -I experiments/retrieval-modes/selftest.py
python3 -I experiments/analysis/derive_retrieval_modes.py --self-test
python3 -I experiments/analysis/compare_runs.py --self-test
python3 -I experiments/retrieval-modes/selftest.py --draft $HOME/scholarchain-data/bench-drafts/benchmark-draft.json
```

The last command is from the manifest's "pre-approval validation" step. Expected: exit 0. The
draft file is outside the repository and is read-only, and the human has confirmed it exists.

The self-tests pass on a filled manifest and start no external process (reviewer finding B1,
fixed by experiment-engineer, round 3). `selftest.py` is part of S0.4.

Stop rule: each command that is run must exit 0 (`--validate-only` prints
`validate-only: OK`). Otherwise do not make the approval commit and do not start S1.

**S0.4a** Approval commit (human; the second half of operator step 0). It sets
`approval.approved = true`, `approved_by`, `approved_commit = <content commit>` and
`cost_approved = true`. Today the approval block is `approved: false`. From the approval commit
to the post-window publish, nothing is committed and the tree stays clean. The runner refuses a
dirty tree with exit 3, and `deploy.sh --phase push` needs a clean tree at HEAD.

**S0.5** Operator environment (human shell only): `AWS_PROFILE=<profile>`, `AWS_REGION=us-east-2`
(manifest `region`), `SCHOLARCHAIN_EXPERIMENT_API_KEY`, `SCHOLARCHAIN_EXPERIMENT_VOYAGE_API_KEY`
and `SCHOLARCHAIN_SMOKE_API_KEY`, read from Secrets Manager into the shell. Optionally set
`SCHOLARCHAIN_REDACT_LITERALS` to the `<vector-bucket>` name (manifest preconditions). No key is
ever printed, echoed, logged or written. The tools the manifest lists are python3 3.9+, aws CLI v2
with the s3vectors commands, terraform, git, jq and shasum. Also docker for the push and the
session-manager-plugin for S2.

**S0.6** Permissions: the human confirms, read-only and before S3 (preferably before the
window), that `<profile>` allows `s3vectors:GetIndex`, `s3vectors:QueryVectors` and
`s3vectors:GetVectors` on the dev vector bucket and its three indexes (`researcher-profile-v1`,
`paper-abstract-v1`, `collaboration-community-v1`). GetVectors is needed because `returnMetadata`
requires it. The operator profile is not defined in Terraform (README S3-S5 notes). It is
UNVERIFIED whether it holds GetVectors, and also UNVERIFIED whether QueryVectors needs
`kms:Decrypt` on the storage key for it. The stack's own task and live-test roles hold that
permission (README S3-S5 notes). The human confirms both. Any IAM change is made before the
window, as a reviewed change. It is **never made live during the window** (see S3).

**S0.7** Nobody else uses the dev API or the dev graph routes during the window (manifest
preconditions).

## S1. Turn-on apply (human, outside Claude Code)

**S1.1** Build and push the image at `<HEAD>` (clean tree, HEAD is the approval commit or later
with no change since):

```
infra/scripts/deploy/deploy.sh --env dev --phase push
```

Stop rule: a non-zero exit stops the window before anything is turned on. If the scan wait exits
4, apply the by-digest scan check in the Neptune window runbook, step 4.1a (COMPLETE with 0
CRITICAL). Otherwise stop.

**S1.2** dev.tfvars, edited by the human only. In one edit: `enable_nat = true`,
`enable_service = true`, `enable_ingress = true`, `enable_neptune = true`,
`enable_neptune_loader_host = true`, `create_dashboard = true` (the demo uses the dashboard) and
`image_tag = <HEAD>`. Kept unchanged: `neptune_deletion_protection = false`, left by Thursday's P9
and not changed since (ASSUMED, because the tfvars are not read here; the S1 plan is the check,
see S1.3), plus `ecs_service_max_capacity = 1`, `ecs_cpu_target_percent = 60`,
`enable_emr = false` and `create_emr_bucket = true` (README row S1). Human decision, round 3:
there is no deletion-protection step. The cluster is created unprotected. S7 removes it in one
plan with no final snapshot, and the graph is rebuilt from the load files if needed (README
"S1 and S7, deletion protection" note).

**S1.3** Plan:

```
infra/scripts/deploy/plan.sh --env dev
```

Expected: **README row S1**. It gives 50 / 1 / 1 if `create_dashboard` was `false` before, and
49 / 2 / 1 if it was already `true` (the dashboard body then changes in place). The only destroy
is the replaced `aws_ecs_task_definition.services[0]`. `--accept-destroy`: none. These counts
come from the Terraform source, not from a real plan. The human's plan is the authority.

Check in the plan: `aws_neptune_cluster.this[0]` is created with `deletion_protection = false`
(and so `skip_final_snapshot = true` and `backup_retention_period = 1`, README row S1). **If it
shows `deletion_protection = true`, do not apply**, because S7 would then fail. The human sets
`neptune_deletion_protection = false` in dev.tfvars and plans again (S1.3). Drop the window only if
the new plan still shows `true`. Nothing is on yet, so no teardown is needed.

Stop rule: **if the plan differs from row S1 in any count or address, do not apply.** Stop,
report, discard the saved plan and ask infra-engineer. Row S1 also says to stop on `aws_iam_role_policy.loader_neptune_load[0]`
in any form, any EMR resource or `aws_kms_key.emr`, a change to `aws_vpc_endpoint.s3`, or any
stateful destroy. Also stop on plan.sh exit 4 or 5 (Neptune window runbook, section 9). Nothing
has been turned on yet, so no teardown is needed.

**S1.4** Apply the saved plan (human). Stop rule: a failed apply means re-running plan.sh and
reviewing it. Never hand-delete resources. If anything billable was created, go to
[Teardown on abort](#teardown-on-abort).

**S1.5** Roll and verify:

```
infra/scripts/deploy/deploy.sh --env dev --phase roll
infra/scripts/deploy/deploy.sh --env dev --phase verify
```

Expected: 1 desired and 1 running task (Neptune window runbook, step 4.5). E requires max
capacity 1 and one task (manifest `require_single_task_at_start`, `expect_autoscaling`). Stop
rule: if the roll fails, the deployment circuit breaker rolls back. Then run
`infra/scripts/rollback/rollback.sh --env dev --previous` and verify, and go to
[Teardown on abort](#teardown-on-abort).

## S2. Load the graph into Neptune, then counts and smoke

**S2.1** Follow the [Neptune window runbook, section 5](./neptune-window-runbook.md#5-loading-the-graph-into-neptune-loader-host),
steps 5.1 to 5.7, as written: load files, upload under a fresh run prefix, loader host access
through Session Manager only, the nodes job and then the edges job, counts, node IDs and smoke.
This runbook does not repeat those commands or their expected values. Section 5 is the single
source for them.

**S2.2** Stop rules are those of section 5 and section 9 of the Neptune window runbook. Among
them: the host is not Online or the session cannot open a data channel (5.3); a load job does not
reach LOAD_COMPLETED with zero errors (5.4); the counts differ from 5.5; a 5.6 node ID is
missing; smoke fails (5.7). Any of these stops the window. Do not run S3. Go to
[Teardown on abort](#teardown-on-abort). Do not reload during this window unless storage-engineer
has reviewed the error (Neptune window runbook, section 9).

Expected graph counts after the load: those in README row S2 (nodes and relationships), the same
values as Neptune window runbook step 5.5. They are expectations from the load files. They have
not been measured in this window until the human runs 5.5.

**S2.3** S2 has no apply (README row S2: 0 / 0 / 0, no plan). There is no D2 scaling apply in
this window, so the loader host is not turned off early (Neptune window runbook, step 5.8, does
not apply). It stays on until S7, which also leaves a host for a reload if S3 or S4 shows a load
problem (README S2 notes).

Optional variant (human choice, README S2 notes): an S2-off apply with only
`enable_neptune_loader_host = false`, expected 0 / 0 / 8 † (the loader host 8). Stop on any
Neptune destroy. It registers a new task-definition revision, so after it use smoke, not
`deploy.sh --phase verify`. If S2-off is applied, S7 expects 1 / 1 / 42 instead of 1 / 1 / 50.

## S3. FIRST LIVE PROBE (before any E run)

The probe runs once, alone, before any E run. **Exit 0 (`probe_only_ok`) is the only way on to
S4.**

**S3.1** Command. Run it directly, not through the runner (see Assumptions), with the raw output
in the data root outside the repository:

```
SCHOLARCHAIN_EXPERIMENT_OUTPUT=<data root>/experiments/e-retrieval-modes-dev/<UTC stamp>-probe/output python3 -I experiments/retrieval-modes/run.py --manifest experiments/manifests/e-retrieval-modes-dev.json --probe-only; echo "exit=$?"
```

`run.py` refuses an unset `SCHOLARCHAIN_EXPERIMENT_OUTPUT` and any value inside the repository
(`experiments/collectors/sc_exp.py`, `raw_root`). The probe writes a create-only raw run under
`<output>/raw/e-retrieval-modes-dev/`. Record the raw directory it prints.

**S3.2** Exit codes (the same in S3.2, S3.3 and Abort and rollback; S3.3 is authoritative):
0 = completed or probe_only_ok: go on. 1 = configuration error: nothing ran (for example
SCHOLARCHAIN_EXPERIMENT_OUTPUT unset or inside the repository); fix it and rerun; no teardown.
2 = usage error: nothing ran; fix the command and rerun; no teardown. 3 = refused or
precondition_failed (including the neighbors precheck). 4 = stopped_probe_no_citable_id,
stopped_probe_failed, or interrupted. 5 = stopped_permission_denied (a 403 from S3 Vectors
anywhere; no IAM change in the window). 6 = stopped_probe_unmapped_ids. 7 = failed_exception.
Every non-zero exit except 1 and 2 stops the window: go to S7 (teardown).

What it checks (the manifest and the `run.py` docstring, `--probe-only`):

- (a) The graph neighbors route, `GET /v1/graph/nodes/{seed}/neighbors`, on the manifest's
  `precheck_node_id`, with the benchmark parameters (`edgeType=COAUTHORED_WITH`, `depth=1`,
  `limit=25`, window `1000-2027`). It requires 200, schema `scholarchain-graph-neighbors.v1` and
  the four parameters echoed (manifest `precheck_note`). **This route has never run live.** A
  failure is exit 3 and is recorded.
- (b) The S3 Vectors permissions, FIRST among the vector checks. Per needed index it sends
  GetIndex and one QueryVectors with `returnMetadata` (top_k 1, a fixed unit vector, no paid
  call). The profile needs `s3vectors:QueryVectors`, `s3vectors:GetVectors` and
  `s3vectors:GetIndex`, because `returnMetadata` requires GetVectors. Any 403 is exit 5,
  `stopped_permission_denied`.
- (c) Vector hits carry citable `res:` / `work:` IDs (one Voyage embedding of the first in-scope
  question and one QueryVectors per needed index). Otherwise exit 4.
- (d) The vector-hit IDs map to graph nodes through `GET /v1/graph/nodes/{id}`. Otherwise exit 6,
  `stopped_probe_unmapped_ids`.

The probe makes one paid Voyage embedding call (step (c)). The per-call cost is UNVERIFIED and is
covered by the manifest's `est_embedding_cost_cap_usd`.

**S3.3** `run.py` exit codes and actions. They apply to the probe (S3) and to the full runs (S4).
This table is authoritative for `run.py` exit codes. Sources: experiment-engineer's round 3 report, the `run.py`
docstring ("Exit codes"), and, for exit 1, code-reviewer round 4 (N3). `sc_exp.raw_root` raises
`SystemExit` with a message after the approval gates and before any call.

| Exit | Outcome / meaning | Action |
| --- | --- | --- |
| 0 | completed or `probe_only_ok` | Go on. Probe: record the raw directory, then S4. Full run: derive, then run 2. |
| 1 | configuration error: nothing ran (for example `SCHOLARCHAIN_EXPERIMENT_OUTPUT` unset or inside the repository) | Fix it and rerun. No teardown. |
| 2 | usage error: nothing ran | Fix the command and rerun. No teardown. |
| 3 | refused or `precondition_failed` (including the neighbors precheck). No raw run on a refusal; no paid call | Stop the window: go to S7 (teardown) ([Teardown on abort](#teardown-on-abort)). |
| 4 | `stopped_probe_no_citable_id`, `stopped_probe_failed`, or interrupted (SIGINT/SIGTERM) | Stop the window: go to S7 (teardown). |
| 5 | `stopped_permission_denied` (a 403 from S3 Vectors anywhere, in the probe or the per-question loop) | Stop the window: go to S7 (teardown). Keep the run as evidence. **No IAM change in the window.** |
| 6 | `stopped_probe_unmapped_ids` | Stop the window: go to S7 (teardown). |
| 7 | `failed_exception`: an unhandled exception after the raw run exists. `outcome.json` has `exception_type`, `stage` and a redacted message, and `SHA256SUMS` is written. `cloudwatch.json` is not collected on this path | Stop the window: go to S7 (teardown). Keep the run and publish it as evidence. |

Every non-zero exit except 1 and 2 stops the window: go to S7 (teardown). That includes a code
not listed here. Report such a code to experiment-engineer.

Under `scripts/run-experiment.sh` (S4), any non-zero `run.py` exit shows as the runner's exit 4.
The real code is in `stdout.log` and `outcome.json`.

`run.py` runs the same approval gates for every network run, including a direct full run. A
direct run that is not approved is refused with exit 3, before a raw run exists.

**S3.4** Evidence: every stopped probe is kept as evidence and **never deleted, moved or edited**.
That covers its raw directory under `<data root>` (`probe.json`, `outcome.json`, the redacted
error) and the terminal exit code. It is published with the window's other runs after teardown
(see [After the window](#after-the-window)) and reported as a negative result.

## S4. Experiment E: two full runs, then derivation

**S4.1** Preconditions. All of these must hold, or do not start (manifest `preconditions`,
`stopping_rule`, `run_window`; runner header):

- S3 exited 0 in this window.
- The approval commit exists (`approved = true`, `approved_by`, `approved_commit` = the content
  commit, `cost_approved = true`). The manifest apart from its approval block is unchanged since
  then.
- The benchmark `review` is filled. `question_set_sha256` is non-null and equals the committed
  file.
- The cost caps are filled: `est_embedding_cost_cap_usd` and `est_aws_cost_cap_usd`. Also
  `est_model_cost_cap_usd = 0` and `max_paid_queries = 0`, because E makes no LLM call.
- The tree is clean and nothing has been committed since the approval commit.
- Max capacity 1 and one running task (S1.5).

**S4.2** Check, then run 1 (manifest operator steps "check" and "run 1"):

```
scripts/run-experiment.sh --manifest experiments/manifests/e-retrieval-modes-dev.json --mode check
scripts/run-experiment.sh --manifest experiments/manifests/e-retrieval-modes-dev.json --mode run
```

The runner exits 0 when the command exited 0, 3 when it refuses (not approved, dirty tree,
invalid manifest), and 4 when the command failed or timed out. It then prints
"the experiment command exited <RC>" (`scripts/run-experiment.sh`). The run itself repeats
preflight and the probe. Any non-zero `run.py` exit shows as the runner's exit 4. Read the real
code (S3.3 table) from `stdout.log` and `outcome.json`. The wall limit per run is
`resource_limits.max_wall_seconds`.

Stop rule: any non-zero exit of `--mode check` or `--mode run` stops E. Record the runner exit,
the real `run.py` code from `stdout.log` and `outcome.json`, and the raw directory. Do not start run 2. Go to
[Teardown on abort](#teardown-on-abort). A failed, stopped or interrupted run is kept and
reported (manifest `stopping_rule`).

**S4.3** Derive run 1:

```
python3 -I experiments/analysis/derive_retrieval_modes.py --raw <raw run dir printed by the command>
```

Stop rule: a non-zero exit is recorded and does not touch the raw run (the outputs are
create-only, next to the raw run). The derivation can be re-run after the window, so it does not
by itself force a teardown.

**S4.4** Run 2 (reproduction): the same `--mode run` command, with the same stop rule as S4.2.
Then derive it as in S4.3. Then run the manifest's `reproduction.command`:

```
python3 -I experiments/analysis/compare_runs.py --manifest experiments/manifests/e-retrieval-modes-dev.json --a <derived dir of run 1>/summary.json --b <derived dir of run 2>/summary.json --out <data root>/experiments/e-retrieval-modes-dev/<stamp of run 2>/output/derived/e-retrieval-modes-dev/reproduction-<run1>-<run2>.json
```

The manifest needs two runs for its reproduction gate. The tolerances are declared in the
manifest (`reproduction.tolerances`). The verdict is recorded as measured. A NOT REPRODUCIBLE
verdict is a result, not a reason to run a third time in this window.

**S4.5** No parameter or file changes between or during runs (manifest `stopping_rule`).

## S5. Rough demo (dashboard plus one live POST /v1/query)

Run S5 only after S4, so that the demo adds no load during the E runs (manifest preconditions).

**S5.1** Dashboard: open the CloudWatch dashboard that `create_dashboard = true` created in S1,
in the console. Do not record its name, ARN or account ID in the demo or in notes. Its exact name
and console path are UNVERIFIED here.

**S5.2** One live `POST /v1/query`. **This calls an LLM.** The service's answer carries a
`modelId` and `usage.inputTokens` / `usage.outputTokens`
(`modules/services/src/test/resources/examples/sync-answer.json`). `scripts/smoke-test.sh`
describes one query workflow as "one generation call plus its embedding calls" and marks it
"COSTS MONEY". Cost: UNVERIFIED. The smoke script's own unmeasured estimate budgets at most
USD 0.10 per query workflow, and it says to check the price of the configured
`generation_model_id`. This call is outside E: E's `est_model_cost_cap_usd = 0` does not cover it.

The request shape follows `modules/services/src/test/resources/examples/query-request.json`. The
key goes in through a mode-600 header file, so it never appears on the command line or in the
output. The body goes to a file outside the repository and the headers are not printed:

```
umask 077; HDR="$(mktemp)"; OUT="$(mktemp)"; printf 'X-API-Key: %s\n' "$SCHOLARCHAIN_SMOKE_API_KEY" > "$HDR"
curl -sS --proto '=https' -o "$OUT" -w 'status=%{http_code}\n' -H @"$HDR" -H 'Content-Type: application/json' --data-binary '{"question": "<question>", "mode": "auto", "includeDatasetExcerpts": false, "constraints": {}}' "<base-url>/v1/query"
rm -f "$HDR"; jq '{status: (.result.abstention // "answered"), modelId: .result.modelId, usage: .result.usage}' "$OUT"
```

- `<question>` is one question chosen by the human, for example one from the benchmark. It has no
  personal or sensitive text.
- Expected: 200 with a `result` (answered within the sync window), or 202 with a job reference.
  On 202, read `GET <base-url>/v1/jobs/{jobId}/result` with the same header file (examples
  `async-job.json`, `job-result.json`). Recreate the header file the same way before that call,
  then remove it.
- Never use `curl -v`, never print request headers, and never paste the base URL into a kept
  transcript.
- Which API key the human uses for the demo (the smoke key or the experiment key) is the human's
  decision. UNVERIFIED which one the dev service accepts for `/v1/query`.

Stop rule: one query only. A non-2xx status, a timeout or an unexpected body is recorded and not
retried in a loop. Go to S7 either way. A failed demo means S7 now
([Teardown on abort](#teardown-on-abort)).

## S6: dropped (human decision, round 3)

## S7. FULL teardown (human apply)

**S7.1** dev.tfvars: `enable_neptune = false`, `enable_neptune_loader_host = false`,
`enable_service = false`, `enable_ingress = false`, `enable_nat = false`,
`create_dashboard = false`. For every other key, README row S7 is the reference.

`image_tag` and `create_emr_bucket = true` are kept (README row S7). `neptune_deletion_protection`
stays `false`, as at S1. The cluster is removed with no final snapshot, and the graph is rebuilt
from the load files if needed (README "S1 and S7, deletion protection" note; Neptune window
runbook, step 7.1, F1 (c)).

**S7.2** Plan, with the `--accept-destroy` arguments that README row S7 lists:

```
infra/scripts/deploy/plan.sh --env dev --accept-destroy 'aws_neptune_cluster.this[0]' --accept-destroy 'aws_neptune_cluster_instance.primary[0]'
```

Expected: **README row S7**, 1 / 1 / 50, or 1 / 1 / 42 if the optional S2-off was applied. Both
are approximate, as for P10. These counts come from the Terraform source, not from a real plan.
The human's plan is the authority. If it differs, stop and report before applying.

- Expected destroys: the Neptune 7, the loader host 8 (unless S2-off), the service 9, the
  ingress 21, the NAT 3, `aws_cloudwatch_dashboard.runtime[0]`, and the replaced task definition
  (the Neptune endpoint reverts to the placeholder).
- Expected change in place: `aws_iam_role_policy.ecs_task`.
- Row S7 note: with `create_query_audit_table = false`, the service group is 7 and the count is
  1 / 1 / 48.

Check in the plan: the destroy of `aws_neptune_cluster.this[0]` shows
`deletion_protection = false`. **If it shows `true`, do not apply.** The cluster delete would fail
against deletion protection, possibly after other resources were already destroyed (README
"S1 and S7, deletion protection" note). Stop and decide outside the window. Neptune keeps
billing until then. No agent acts on it, no state is edited, and no ad-hoc CLI change is made.

Stop rule: **if the destroy list differs from row S7, do not apply.** Row S7 names these stop
cases: any EMR resource, any `aws_kms_key`, the EMR bucket set, `aws_s3vectors_*`,
`aws_dynamodb_table.*`, `aws_secretsmanager_secret.*`, ECR, `loader_neptune_load[0]`, and a
change to `aws_vpc_endpoint.s3`. A missing or extra address also stops the apply. Stop, report,
discard the saved plan and ask infra-engineer the same day. Neptune must not stay on overnight,
so the human decides with infra-engineer how to reach a reviewed S7 plan before the day ends
(Neptune window runbook, section 9: "Any doubt: teardown first, investigate after").

**S7.3** Apply the saved plan (human). If the S7 apply fails, record the error and **do not
re-run the apply**. Decide outside the window, with no agent action, no state edit and no ad-hoc
CLI change. Never hand-delete resources.

**S7.4** Drift-check plan (a plan only, never applied):

```
infra/scripts/deploy/plan.sh --env dev
```

Expected: 0 / 0 / 0 † (README row S7 and its notes: the P11 drift check), with no change to
`aws_vpc_endpoint.s3` (Neptune window runbook, step 7.4). Stop rule: if it shows any change, do not apply. Record it and ask
infra-engineer.

**S7.5** Read-only check afterwards: no Neptune cluster or instance, no loader host instance, no
NAT gateway or unattached Elastic IP, no ECS service, no API Gateway API or VPC link, no leftover
network interfaces, and no dashboard. These items come from the Neptune window runbook, section 8,
"Check afterwards". The exact read-only commands are UNVERIFIED there and here.

After S7 nothing from S1 is on.

## Teardown on abort

Any stop at S3, S4 or S5 jumps straight to **S7** (S6 was dropped), with no further probe, run
or demo.
Neptune is never left on. The same holds for a stop at S2, or after the S1 apply (S1.4, S1.5),
because Neptune is already on then (see Assumptions).

1. Stop starting new runs or requests. An interrupted E run is kept. `run.py` records an
   interrupt (SIGINT/SIGTERM) as exit 4 (S3.3).
2. Keep every raw directory, stopped probe and log as evidence. Delete nothing.
3. S7 (S7.1 to S7.5), with its stop rules unchanged.
4. Record which step stopped, its exit code and its raw directory. Route the cause to its owner
   after the window: IAM to infra-engineer, the neighbors route or the query path to
   service-engineer, vector content or mapping to storage-engineer or rag-engineer, and the
   runner or probe to experiment-engineer.

If S1.3 stopped before the apply, nothing was turned on and no teardown is needed.

## Abort and rollback

- Unexpected plan content against README rows S1-S7, plan.sh exit 4 or 5,
  `aws_iam_role_policy.loader_neptune_load[0]` in any form, or any EMR resource: do not apply.
  Discard the saved plan and ask infra-engineer (Neptune window runbook, section 9).
- S1 plan shows `deletion_protection = true` on `aws_neptune_cluster.this[0]`: do not apply.
  The human sets `neptune_deletion_protection = false` in dev.tfvars and plans again. Drop the
  window only if the new plan still shows `true`. Nothing is on yet, so no teardown is needed
  (S1.3).
- A failed apply at S1: re-run plan.sh and review it. A failed apply at S7: record the error, do
  not re-run, and decide outside the window (S7.3). Never hand-delete resources.
- A failed roll: the deployment circuit breaker rolls back. Then run
  `infra/scripts/rollback/rollback.sh --env dev --previous` and verify. Then teardown on abort.
- Loader host problems or a failed load: the Neptune window runbook, steps 5.3 and 5.4 and
  section 9. Then teardown on abort.
- Probe or run exit codes (the same as S3.2; S3.3 is authoritative): 0 = completed or
  probe_only_ok: go on. 1 = configuration error: nothing ran (for example
  SCHOLARCHAIN_EXPERIMENT_OUTPUT unset or inside the repository); fix it and rerun; no teardown.
  2 = usage error: nothing ran; fix the command and rerun; no teardown. 3 = refused or
  precondition_failed (including the neighbors precheck). 4 = stopped_probe_no_citable_id,
  stopped_probe_failed, or interrupted. 5 = stopped_permission_denied (a 403 from S3 Vectors
  anywhere; no IAM change in the window). 6 = stopped_probe_unmapped_ids. 7 = failed_exception.
  Every non-zero exit except 1 and 2 stops the window: go to S7 (teardown).
- IAM: never changed live during the window, for any reason.
- No data repair, schema change or resource deletion by hand. Those go to their owners or to the
  human outside this runbook.
- Running out of day before S7: stop starting runs and go to S7 now.
- Any doubt: teardown first, investigate after.

## Cost

This runbook states no cost figures of its own. The orchestrator is computing the window
estimates separately.

- E per run: the manifest's `resource_limits`. These are `est_embedding_cost_cap_usd`,
  `est_aws_cost_cap_usd` (both `null` until the human fills them, S0.2), `est_model_cost_cap_usd`
  (0, no LLM call) and `max_paid_queries` (0), plus the count caps `max_embedding_requests`,
  `max_embedding_input_tokens`, `max_vector_queries`, `max_graph_requests` and
  `max_wall_seconds`. See also `resource_limits.cost_note`. It says the Neptune hours of the
  window dominate AWS cost and are planned with the window.
- S3 probe: one paid Voyage embedding (S3.2). The amount is not yet measured. It is covered by
  the embedding cap.
- S5 demo: one LLM query workflow. Cost UNVERIFIED (S5.2). It is not covered by E's caps.
- Window infrastructure (Neptune, the loader host, NAT, the service, ingress and the dashboard,
  from the S1 apply to the S7 apply): see the orchestrator's estimate. For hourly rate references
  from the Phase 15 window (estimates, not measured), see the Neptune window runbook, section 8.
- Project spend limit: README "Project spend limit".

## Known issues (open)

- **m5**: the approval gate in `run.py` is a copy of the gates in `scripts/run-experiment.sh`,
  so the two can drift apart. This matters more now, because the copy guards every network run,
  including direct full runs, not only the probe. The copy does not refuse `GIT_DIR`,
  `GIT_WORK_TREE`, `GIT_CONFIG_*` or the other `GIT_*` variables that the runner refuses. It also
  skips some of the validate-manifest checks: `hypothesis`, `stopping_rule`, `seed`, `metrics`,
  `metric_locations`, the `max_wall_seconds` range, and NUL or newline characters in command
  elements. Mitigation: run S3 and S4 from a clean shell with no `GIT_*` variables set, and keep
  the S0.4 checks.
- **n2**: when a probe QueryVectors call fails with something other than a 403, the outcome is
  labelled `stopped_probe_no_citable_id` instead of `stopped_probe_failed`. The exit code (4) is
  correct. Read the actual error in `probe.json`.
- **N2** (code-reviewer round 4; not the same item as n2 above): a SIGTERM or Ctrl-C during the
  settle sleep or the CloudWatch collection of a completed run leaves `outcome.json` saying
  "completed" but exits 4, with no `cloudwatch.json`. The question data is intact. Treat it as a
  stop (exit 4, then S7), and record in the window notes that the run's questions completed.
- **N4**: if printing the stop line or `run.close()` fails after `outcome.json` is written, the
  run keeps its stop outcome (for example `stopped_permission_denied`) but exits 7. Read
  `outcome.json` for the real cause. The action is still stop and teardown.
- **N5**: the r1 tests cover a CloudWatch failure only on exits 5, 6 and 4. They do not cover it
  on completed, `probe_only_ok` or a probe-step-1 exit 3. Those paths use the same `finish()`
  code, so the risk is low. If `cloudwatch.json` has an error field on such a run, the exit code
  and outcome still hold.

## Assumptions

- S3 runs `run.py` directly, with `SCHOLARCHAIN_EXPERIMENT_OUTPUT` set outside the repository,
  because `scripts/run-experiment.sh` passes no extra arguments to the command (it accepts only
  `--manifest`, `--mode check|run` and `--data-root`). It also reports any non-zero command exit
  as its own exit 4, which would hide the probe's real code (S3.3). If experiment-engineer routes
  the probe through the runner instead, follow their instruction.
- S0 (preconditions) is added before S1, so that a missing approval or a null field cannot stop
  S3 or S4 after Neptune is on.
- Teardown on abort also covers stops at S1.4, S1.5 and S2, not only at S3 to S5, because
  Neptune is billing from the S1 apply.
- S5 runs after both E runs, so that the demo puts no load on the graph routes during E.
- S1.1 pushes the image before the S1 plan, as in the Neptune window runbook step 4.1a and
  README row S1.

## After the window

After S7 and its drift check, follow the manifest's "post-window publish" operator step:
`experiments/collectors/publish_raw.py --output <data root>/experiments/e-retrieval-modes-dev/<stamp>/output`
for every run, including every stopped probe. Then review `git status` and make ONE commit
(human). The procedure is in the Neptune window runbook, section 10, steps 1 to 4.
