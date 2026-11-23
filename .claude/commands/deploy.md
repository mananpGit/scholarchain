---
description: Run an approved ScholarChain deployment to dev or staging through deploy-engineer, after a human has applied the reviewed Terraform plan.
argument-hint: <env dev|staging> <release-commit-sha> <approved-plan-reference>
disable-model-invocation: true
---

# /deploy

**Responsible agent:** `deploy-engineer`. The orchestrator routes the work and does not deploy itself.

Arguments: `$ARGUMENTS`

## Gates (the orchestrator checks the first two before invoking, and deploy-engineer re-checks all of them)

1. **Environment approved.** The environment is `dev` or `staging`. For anything else, including `course`, stop: production and `course` deploys are run by a human.
2. **Human apply confirmed.** The human has confirmed in this conversation that the referenced plan (run by a human, because agents do not read Terraform state) was reviewed and applied outside Claude Code. If not, stop and ask. No agent runs `terraform apply`.
3. **Clean tree.** `git status --porcelain` is empty, and HEAD equals the release commit.
4. **Rollback path.** A previous release record exists under `records/releases/` (or this is the first release and the human has acknowledged that), and `infra/scripts/rollback/` contains a rollback script for the environment.
5. **Smoke tests.** These run after the deploy. A failure triggers the rollback gate.

## Procedure

1. Invoke `deploy-engineer` with the environment, commit, and plan reference from the arguments, and nothing else.
2. deploy-engineer runs `infra/scripts/deploy/*` except `plan.sh` with `--env <env>`, then `infra/scripts/smoke/*` with the same `--env` and no `--base-url`, and on failure `infra/scripts/rollback/*` followed by smoke again.
3. deploy-engineer writes `records/deployments/<...>` and `records/releases/<...>`.
4. Relay deploy-engineer's report verbatim to the human, including the outcome (DEPLOYED, ROLLED BACK, or ABORTED) and any escalations.

If any script needs changes, route to `infra-engineer`. If code is at fault, route to the owning module agent. Never edit scripts during a deploy.
