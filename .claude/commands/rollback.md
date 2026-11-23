---
description: Roll a ScholarChain environment (dev or staging) back to a previous release using the approved rollback scripts.
argument-hint: <env dev|staging> <target-release-id> [incident-id]
disable-model-invocation: true
---

# /rollback

**Responsible agent:**
- `deploy-engineer` for planned rollbacks (no incident ID given).
- `incident-responder` when an incident ID is given, meaning a rollback during a declared incident.

Arguments: `$ARGUMENTS`

## Gates

1. **Environment approved.** The environment is `dev` or `staging`, as enforced by the agent fence on the rollback and smoke scripts. For production or `course`, stop: a human runs it on the agent's recommendation.
2. **Target release exists.** The target release is recorded under `records/releases/`.
3. **Rollback only.** The approved `infra/scripts/rollback/*` script exists. No ad-hoc commands, no Terraform apply, and no data restore or deletion. Data repair is a human escalation.
4. **Smoke tests pass after the rollback.** `infra/scripts/smoke/*` is run against the environment.

## Procedure

1. If an incident ID is present, invoke `incident-responder`. Otherwise invoke `deploy-engineer`. Pass the environment, target release, and incident ID only.
2. The agent runs the rollback script with `--env <env>`, then the smoke scripts with the same `--env`, and reports.
3. Record-keeping: deploy-engineer updates `records/releases/`. For incident rollbacks, incident-responder writes `docs/incidents/<id>`, and the orchestrator then asks deploy-engineer to append the release record.
4. Relay the report and escalations to the human.
