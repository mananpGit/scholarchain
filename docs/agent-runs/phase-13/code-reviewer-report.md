STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Read-only review of the uncommitted Phase 13 working-tree changes on top of HEAD 47c43b0: the new scripts/** (10 files) and the modified infra/terraform/runtime/{ingress.tf, variables.tf, ecs.tf, iam.tf, README.md}, infra/scripts/deploy/deploy.sh and infra/scripts/rollback/rollback.sh, including the F5 and N4 fix checks and infra-engineer's questions (a) and (b).
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (no shell). Read, Grep and Glob on the local tree only. One GitHub get_commit call for 47c43b0 failed with 401 Bad credentials, so the contents of commit 47c43b0 are UNVERIFIED by the reviewer.
TEST RESULTS: tests not verified by reviewer. No sbt check, shellcheck, bash -n, terraform or scripts/check.sh output was supplied.
VALIDATION RESULTS: none run. Syntax of the three unlinted wrappers checked by reading only.
ASSUMPTIONS: The working tree is the Phase 13 state. The scripts/* write_allow entry came from the human's commit 47c43b0. Executable bits UNVERIFIED.
RISKS: (1) Redaction misses private IPs inside EC2 DNS names. (2) On macOS without GNU timeout, wrapper timeouts do not limit run time. (3) An OCI index push would be refused by the N4 check only after the push, using up the immutable SHA tag (UNVERIFIED). (4) Junk traffic of any kind now uses up the shared POST /v1/query throttle allowance.
MANUAL ACTION REQUIRED: Human decides on a mode_gated_scripts entry for scripts/run-bounded-pipeline.sh and ratifies adding scripts/** to the docs/agents.md ownership table; accepts or rejects the shared $default throttle risk; decides what scripts/cleanup.sh may plan to delete (F7).
BLOCKED-ON OWNER: factory-engineer (F1). infra-engineer for F2 to F9.
BLOCKED-ON EVIDENCE: .claude/hooks/agent-policy.json:18-27 has mode_gated_scripts entries only for the two infra/scripts/pipeline scripts. docs/agents.md section 2 does not list scripts/** while agent-policy.json:102 lists "scripts/*".
NEXT GATE: infra-engineer fixes F2 to F9, factory-engineer drafts F1 entries, then the human runs scripts/check.sh and sbt check and the reviewer re-reviews.

## Verdict
REQUEST_CHANGES. No code defect blocks the change. One process item (F1) and several should-fix items.

## Findings
- F1 blocker (process): scripts/run-bounded-pipeline.sh forwards --mode submit; docs/agents.md section 4 requires a mode_gated_scripts entry for every submitting script. Mitigated today (no agent bash_allow for scripts/, SUBMIT_ENABLED=false in the delegated script, --confirm-human-submit). Related: docs/agents.md section 2 does not list scripts/**. Orchestrator note: the human's work order says not to report BLOCKED-ON factory-engineer for these fence entries and to list them as open items; recorded as open items.
- F2 should-fix: scripts/archive-evidence.sh:107-108 IPv4 redaction misses `ip-10-0-1-23.<region>.compute.internal` and an address followed by a sentence-final "."; wrap sed in LC_ALL=C (line 101). Nit: AROA/AIDA IDs not covered.
- F3 should-fix: scripts/lib/common.sh:110 sc_retry logs to stdout, corrupting captured output (plan.sh:93 CALLER, archive-evidence.sh:194-195 CloudWatch files).
- F4 should-fix: scripts/lib/common.sh:93/171 perl alarm fallback kills only the direct child; children keep the tee pipe open. Nit: 124/142 not in documented exit codes.
- F5 should-fix (UNVERIFIED): infra/scripts/deploy/deploy.sh:199-205 accepts only single-platform manifests; an OCI index push (containerd store or buildx attestations) wedges a deploy after the push.
- F6 should-fix: ingress.tf:99-100, :160-165 and README.md:57-60, :93-95 say a variant "only slows that caller down"; throttles are shared buckets, so unmatched traffic can keep legitimate queries throttled. Text fix plus human risk acceptance.
- F7 should-fix (escalate): scripts/cleanup.sh:107-111, :126-128 refuses any destroy plan deleting runtime-owned data resources (query_audit table, EMR bucket and bootstrap object, it_test vector index, runtime Neptune), so plan-destroy is refused for any realistic teardown; refusal message points to checklists that do not cover them. Nit: no dirty-tree refusal.
- F8 nit: scripts/run-bounded-pipeline.sh:75 error text omits submit.
- F9 nit: deploy.sh:302, rollback.sh:150 FAILED branch `.events[0:10][]` without `?`/`|| true`; terraform output in smoke-test.sh:131 and archive-evidence.sh:163 has no timeout.

## Verified by reading
- F5 throttle fix closes the spending bypass: Router.scala:137-141, Http.scala:38, JdkHttpServer.scala:147; only spending handler POST /v1/query (ServicesApp.scala:267-279); no explicit POST route; nine GET routes map one-to-one to GET handlers; variables.tf:384-404 limits ordering; ecs.tf precondition removal covered by variables.tf:277-280.
- N4 provenance fix correct and fail-closed (deploy.sh:195-243); pre-signed URL never on argv or printed; used for existing (line 138) and fresh (line 183) tags; iam.tf:234 single-repository read-only action.
- `[]?` changes with explicit empty-case die.
- Smoke API contract matches modules/services (ApiError.scala:26, Ids.scala:25, QueryService.scala:242/400/403-447, Verification.scala:45, Workflow.scala:119, EvidenceService.scala:117). API key only via mode-600 header file, removed by EXIT trap.
- Delegated flags exist and match; nothing runs apply/destroy; submit never default; dirty-tree refusal in deploy, plan, package, pipeline, experiment wrappers; sbt aliases exist; run-experiment approval rules; archive outside repo, S3 only with flag.
- Question (a): exporting SCHOLARCHAIN_EVIDENCE_DIR inside human-run wrappers is acceptable; if scripts/ ever enters an agent bash_allow, --data-root must be refused or script_env_deny extended.
- Question (b): no syntax errors found by reading scripts/deploy.sh, scripts/cleanup.sh, scripts/run-bounded-pipeline.sh; UNVERIFIED until the human runs bash -n and shellcheck.
- Ownership: every changed path is in infra-engineer's write_allow; no constitutional file or module source changed.
