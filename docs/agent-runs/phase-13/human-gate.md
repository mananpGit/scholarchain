# Phase 13

Decision: ACCEPTED

Accepted commit: d19569f4c7b77bc91de518158591d5c05bd113c1

## Overview
Phase 13 adds the reproducible build, deployment and experiment automation under scripts/: check.sh, package.sh, plan.sh, deploy.sh, smoke-test.sh, run-bounded-pipeline.sh, run-experiment.sh, archive-evidence.sh and cleanup.sh, plus the shared scripts/lib/common.sh. The scripts are thin entry points that delegate to the reviewed infra/scripts/*. Agents hold no credentials, so every script was validated with bash -n and shellcheck only which were ran by me. The code reviewer approved after one repair cycle and a confirmation review.

## Criteria
1. A clean checkout can run all non-cloud validation through the documented script: PASS. scripts/check.sh runs 14 gates (json-config, agent-constitution, hook-syntax, sbt-check, dataset-validation, shell-syntax, shell-lint, terraform-fmt, and terraform init and validate for neptune-burst, runtime and storage). ALL GATES PASSED on the working tree at the accepted commit with dirty=false, and again in a fresh clone of the repository at the accepted commit.
2. Terraform planning is reproducible and the plan checksum is archived: PASS. scripts/plan.sh records the plan file, its sha256 and a record.json (commit, workspace, counts, terraform version, delegated exit). The dev plan is 52 to add, 0 to change, 0 to destroy. This gate does not claim byte-identical plans; running the plan twice on the final commit is a Phase 14 check.
3. Deployment cannot proceed without the documented human approval: PASS. deploy.sh refuses a dirty tree, an env other than dev or staging, a missing or wrong plan checksum, and a plan recorded for a different commit. It never runs terraform apply; it prints the apply command for the human. The refusals were exercised and each exited with the refused code.
4. Smoke tests exercise a real bounded collaboration query: PENDING (Phase 14). scripts/smoke-test.sh sends one bounded query only behind --with-llm-query. The default question was changed from a single-researcher question to a co-authorship question after the accepted commit, in the commit that records this gate. The live run in Phase 14 confirms the answer is grounded.
5. The same scripts are used in the README reproduction instructions and the final demonstration: PENDING (Phase 17). README.md does not exist yet; Phase 17 writes it around scripts/*.

## Results
- scripts/check.sh: ALL GATES PASSED, working tree and fresh clone, accepted commit, dirty=false.
- Plan (runtime, dev workspace): sha256 db7171b401f65ddc243a363796358f90063c4db620a9e5be9d8dad131a38e5fb, 52 to add, 0 to change, 0 to destroy.
- Jars: hadoop 726525dfc454e275293031e5de02bd946a53f866f988bdd3958e1e6cf2ba5e8c, spark 575e697a45f4eaf2710792a32c584f1cc321956fa4692c7e8af6a61dd0bbe243.
- Image (arm64): id sha256:a653024b044c495f309e2f64512e79b4dc686d92fef9acd23eaf03da6758b433.
- archive-evidence.sh: 211 files archived outside the repository, redaction scan found no leaks.
- Deploy refusal tests: all refusals behaved as documented.

## Human decisions
- Approved the read-only ecr:GetDownloadUrlForLayer permission on the single ECR repository for the deploy role, needed for the image provenance check.
- Accepted the shared throttle risk: with the explicit POST /v1/query route removed, the default route carries the 1 request per second query limit for all unmatched traffic, so junk traffic can throttle real queries. This caps LLM spend.
- Runtime teardown approach: stopping Neptune, NAT or the service is a normal plan and apply with the switches off, reviewed by the human. cleanup.sh only writes a destroy plan for final project teardown, and never touches the storage stack, S3 data or vectors.
- Made a manual policy edit (commit 47c43b0) so the infra agent can work in scripts/.
- Plan-file slip: a plan file was left in infra/terraform/runtime and was removed before the commit; plans are recorded outside the repository.
- run-bounded-pipeline.sh and run-experiment.sh are human-run only.

## Open items
1. Live verification of all scripts against AWS happens in Phase 14 and Phase 15.
2. Fence follow-ups: add a mode_gated_scripts entry for scripts/run-bounded-pipeline.sh, add a scripts/** row in docs/agents.md section 2, and block scanners from reading plan files.
3. archive-evidence.sh lists SHA256SUMS.tmp inside SHA256SUMS, so shasum -c warns about one file; all other files verify.
4. Nits: perl exec warning in the timeout fallback, the "[FAIL] init" label wording, and plan-destroy on dev being refused by the delegated script.
5. README.md does not exist yet; Phase 17 writes it, using scripts/*.
6. Phase 14: confirm the smoke query returns a grounded co-authorship answer; if the snapshot has none, pass --question with one that does.
7. Phase 14: run the plan twice on the final commit and compare checksums.
8. Phase 12 open items 1 to 8 remain open.
