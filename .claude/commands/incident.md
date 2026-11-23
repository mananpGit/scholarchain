---
description: Open or continue a ScholarChain incident through incident-responder, covering read-only diagnosis, bounded recovery, and an incident report under docs/incidents.
argument-hint: <incident-id> <environment> <symptom summary>
disable-model-invocation: true
---

# /incident

**Responsible agent:** `incident-responder`

Arguments: `$ARGUMENTS`

## Gates

1. **Read-only first.** Diagnosis uses only read-only AWS inspection (`aws-api` MCP server with `READ_OPERATIONS_ONLY=true`), logs, and `infra/scripts/diagnose/*` with `--env dev` or `--env staging`.
2. **Bounded recovery only.** Recovery is limited to `infra/scripts/rollback/*` and `infra/scripts/smoke/*` (no `--base-url`) in `dev` or `staging`. The fence enforces the environment on diagnose, rollback, and smoke scripts. Production and `course` recovery are executed by a human.
3. **Human escalation.** Any data repair, deletion, or restore, schema change, security action (credentials, IAM, KMS, policies, network), destructive operation, or scale change stops and goes to the human with a recommendation.
4. **Report.** The incident report is written to `docs/incidents/<incident-id>`.

## Procedure

1. Invoke `incident-responder` with the incident ID, environment, and symptom summary.
2. Relay each escalation to the human immediately. Do not let any agent act on it without the human's own message approving it.
3. Route follow-ups named in the report to their owning agents (see `docs/agents.md`). If an incident rollback happened, ask `deploy-engineer` to append the release record.
