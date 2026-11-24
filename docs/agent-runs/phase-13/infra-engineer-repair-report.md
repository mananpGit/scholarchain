STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: Phase 13 repair cycle (the one pre-approved cycle), answering code-reviewer REQUEST_CHANGES findings F2 to F9 inside infra-engineer's territory. F1 (mode_gated_scripts entry for scripts/run-bounded-pipeline.sh; docs/agents.md ownership row for scripts/**) is not infra-engineer's; per the human's work order it is an open item, not BLOCKED-ON.
FILES CREATED: none in this cycle (the Phase 13 scripts/ files remain untracked: 9 entry points and lib/common.sh).
FILES MODIFIED: scripts/lib/common.sh, scripts/archive-evidence.sh, scripts/plan.sh, scripts/smoke-test.sh, scripts/cleanup.sh, scripts/run-bounded-pipeline.sh, scripts/run-experiment.sh, scripts/check.sh, scripts/package.sh, scripts/deploy.sh, infra/scripts/deploy/deploy.sh, infra/scripts/rollback/rollback.sh, infra/terraform/runtime/ingress.tf (comments only), infra/terraform/runtime/README.md
COMMANDS RUN:
- `terraform fmt -check -recursive infra/terraform` -> 0
- `terraform -chdir=infra/terraform/runtime init -backend=false -input=false -no-color` -> 0
- `terraform -chdir=infra/terraform/runtime validate -no-color` -> 0 ("Success! The configuration is valid.")
- `trivy config --quiet --skip-files '**/*.tfplan' --format json --output <scratchpad>/trivy-runtime-r2.json infra/terraform/runtime` -> 0; findings unchanged (ecs.tf AWS-0017 LOW, AWS-0034 LOW; monitoring.tf AWS-0095 HIGH; network.tf AWS-0178 MEDIUM; security_groups.tf AWS-0104 CRITICAL; none in ingress.tf or iam.tf)
- `bash -n` -> 0 on scripts/lib/common.sh, scripts/check.sh, scripts/package.sh, scripts/plan.sh, scripts/smoke-test.sh, scripts/run-experiment.sh, scripts/archive-evidence.sh, infra/scripts/deploy/deploy.sh, infra/scripts/rollback/rollback.sh
- `shellcheck -x scripts/lib/common.sh` -> 0; `shellcheck -x scripts/check.sh scripts/package.sh scripts/plan.sh` -> 0; `shellcheck -x scripts/smoke-test.sh scripts/run-experiment.sh` -> 0; `shellcheck -x scripts/archive-evidence.sh` -> 0; `shellcheck infra/scripts/deploy/deploy.sh infra/scripts/rollback/rollback.sh` -> 0
- Refused by dangerous-command-guard (not retried): a `grep` naming scripts/cleanup.sh [terraform-apply-destroy]. bash -n, shellcheck and chmod on scripts/deploy.sh, scripts/cleanup.sh, scripts/run-bounded-pipeline.sh not attempted (guard refuses commands naming them).
TEST RESULTS: No script executed; no AWS, Docker, sbt or LLM calls. The human runs every script.
VALIDATION RESULTS: Terraform fmt, init -backend=false and validate PASS; trivy unchanged. bash -n and shellcheck PASS on 7 of 10 scripts/ files and both infra scripts. Not checked by any tool: scripts/deploy.sh, scripts/cleanup.sh, scripts/run-bounded-pipeline.sh. Reasoned only: redaction rules and perl timeout code.
ASSUMPTIONS:
- GNU timeout (without --foreground) signals its own process group and exits 124 (137 after --kill-after). UNVERIFIED here.
- macOS ships /usr/bin/perl.
- ECR BatchGetImage accepts OCI index and Docker manifest-list media types and returns `.manifests[].platform`, with BuildKit attestations annotated `vnd.docker.reference.type=attestation-manifest`. UNVERIFIED against a live registry.
- IAM unique IDs are a 4-letter prefix plus 16 or 17 characters.
RISKS:
1. The three guard-blocked wrappers are still unchecked by any tool.
2. Redaction is pattern-based and reasoned, not executed. Expected: `ip-10-0-1-23.us-east-2.compute.internal` -> `ip-<IPV4>.us-east-2.compute.internal`; `at 10.0.1.23.` -> `at <IPV4>.`; `1.2.3.4.5` not matched; `"UserId": "AROAABCDEFGHIJKLMNOPQ:alice-session"` -> `"UserId": "<AWS_UNIQUE_ID>:<SESSION>"`; over-redacts four-part version numbers.
3. The perl fallback runs the command in a background process group; a terminal-reading command would stop on SIGTTIN (scripts are non-interactive).
4. F6 residual risk for human acceptance: throttles are buckets shared by all clients; any unmatched traffic spends the `$default` query allowance, so a cheap flood can keep legitimate queries throttled. The design caps model spend, not availability.
5. Carried over: the first-round trivy run parsed the git-ignored plan file infra/terraform/runtime/dev-8bf397dcc494.tfplan once.
MANUAL ACTION REQUIRED: (1) `chmod 755 scripts/deploy.sh scripts/cleanup.sh scripts/run-bounded-pipeline.sh`, then `bash -n` and `shellcheck -x` on them, or run `scripts/check.sh`. (2) Accept or reject the F6 residual risk. (3) Commit, then `scripts/plan.sh --env dev` (expected 52/0/0 with current dev.tfvars; 92/0/0 live window from empty; 0/1/0 against applied B). (4) Run each script and report. (5) Optional for build-engineer: build with `--provenance=false --sbom=false`.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: N/A. Open item F1 for factory-engineer, listed per the human's work order.
NEXT GATE: code-reviewer confirmation of the repair; then the human lints the three blocked wrappers, decides on F6, commits and runs the runtime plan. Gate result: READY FOR HUMAN PLAN.

## Fixes by finding
- F2: redact() sed under LC_ALL=C; `(AROA|AIDA|AGPA|ANPA|AIPA)[A-Z0-9]{16,17}` -> `<AWS_UNIQUE_ID>`, then `<AWS_UNIQUE_ID>:[^"[:space:],;]+` -> `<AWS_UNIQUE_ID>:<SESSION>`; `ip-N-N-N-N` -> `ip-<IPV4>`; IPv4 suffix `([^0-9.]|\.([^0-9]|$)|$)`. Header lists every rule in order.
- F3: sc_retry messages to stderr; new `sc_retry_to FILE N DELAY CMD` writes each attempt to a fresh mktemp file, replacing FILE only on success. Used for CloudWatch export and the sts call in plan.sh.
- F4: GNU timeout/gtimeout (verified by `--version`) with `--kill-after=30`; else perl process-group timeout (setpgrp, TERM to -pgid, KILL after 30 s, exit 124, forwards INT/TERM/HUP); else refuse (exit 3). Exit 142 removed; headers document 124/137.
- F5: check_remote_provenance resolves task architecture first; accepts OCI index / Docker manifest list and resolves the single non-attestation `linux/<arch>` entry by digest, then runs the same config-blob, revision, dirty and architecture checks; anything else exit 3. Local image is checked before push; remote check after push.
- F6: ingress.tf comments and README state shared-bucket throttles and the residual availability risk (new "Accepted risks" bullet pending human acceptance). Text only.
- F7: refusal kept; message and header name aws_dynamodb_table.query_audit, aws_s3_bucket.emr* with aws_s3_object.emr_bootstrap, aws_s3vectors_index.it_test, runtime Neptune cluster and instance, and say their deletion is a human decision done by running infra/scripts/cleanup/cleanup.sh directly. plan-destroy refuses a dirty tree; list mode allowed.
- F8: error text "--mode must be plan or verify, or submit (human-only, requires --confirm-human-submit)".
- F9: FAILED branches use `.events[0:10][]?` with `|| true`; `terraform output` wrapped in `sc_timeout 120` in smoke-test.sh and archive-evidence.sh.

## Who ran what
infra-engineer: syntax and lint only (not on the three guard-blocked wrappers). Human: execution of every script, pending.
