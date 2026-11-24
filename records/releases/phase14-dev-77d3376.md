# Release record: phase 14, env dev, commit 77d3376

Owner: deploy-engineer. Deployment record: `records/deployments/phase14-dev-77d3376.md`.

Redaction: no dates, timestamps, account IDs, ARNs, or endpoint hostnames/URLs.

| Field | Value |
| --- | --- |
| Version | 0.1.0 (image label `org.opencontainers.image.version`) |
| Git commit | `77d33763eb9982d3ad972d59fb4a02738989756b` |
| Environment | dev (workspace dev), region us-east-2, account redacted |
| Applied plan sha256 | `314cb8f8937ff256bca542a3d023a7245f7f2ff2ff9735ba3b1b7f89a6b063ef` (`runtime-dev-stage4.tfplan`, replace=1) |
| Task-definition revision | `scholarchain-dev-services:3` (VERIFIED by agent) |
| Image | `scholarchain/dev/services:77d33763eb9982d3ad972d59fb4a02738989756b` |
| Image tag digest | `sha256:509fbf5cbbe51921ea4629e2c542944424109b52a31587427732e37ce641e97d` (VERIFIED: running = ECR) |
| arm64 manifest digest | `sha256:6ec105c1e145fcb00d2e9293916eea3fcab274cd784fc0e90712625104d28fe4` (from evidence, unverified by agent) |
| Image scan | COMPLETE: CRITICAL 0, HIGH 14, MEDIUM 18, LOW 10, UNDEFINED 1 (MANUAL scan-by-digest, HUMAN-RUN) |
| Push, plan, apply, roll | HUMAN-RUN |
| Agent verify | `infra/scripts/deploy/deploy.sh --env dev --phase verify`: exit 0, VERIFIED |
| Agent smoke (free) | `infra/scripts/smoke/smoke-test.sh --env dev`: exit 0 twice, 5/5 PASS each |
| HUMAN-RUN paid smoke | Run 1: script ALL PASSED (tokens 4744/1256). The LLM path is wired and the `temperature` fix works, but there was no grounded answer (VERIFIED 0, one `DATASET_EXCERPT_UNVERIFIED` claim). Run 2: script FAILED (result-poll 502 `DOWNSTREAM_FAILURE` / `STORE_FAILURE` after the `resolve` stage, and claim-evidence). Expected while the Neptune cost gate is off; not an incident (human ruling). |
| Alarms | 10/10 OK, captured after both paid smokes (`phase14-alarms.json`, HUMAN-RUN) |
| Known limitation | Questions that need graph resolution cannot be answered in dev while the Neptune cost gate is off (expected behaviour). |
| Outcome | **DEPLOYED** (open items in the deployment record) |
| Rollback action | none |

## Release history for `scholarchain-dev-services` in dev (from evidence)

| Revision | Commit | Tag digest | Served traffic | Notes |
| --- | --- | --- | --- | --- |
| 3 | 77d3376 | `sha256:509fbf5c…641e97d` | yes (current) | this release |
| 2 | fe65a3a | `sha256:ea10cc70…c8d58d28` | no | registered by the stage3b apply. The roll was refused (image_tag was not HEAD). |
| 1 | dfd229f | `sha256:8ca8b842…30fcb` | yes (previous) | VERIFIED at its roll. It has the Anthropic `temperature` defect, so the LLM path fails there. |

## Rollback pointer

- A rollback of this release must name its target with `infra/scripts/rollback/rollback.sh --env dev --to-revision N`, chosen by a human. Do not use `--previous`.
- `--previous` would select rev 2 (fe65a3a), which never served traffic and was never smoke-tested. The paid smoke script's failure message suggests `--previous`; do not follow it for this release.
- `--to-revision 1` restores dfd229f, which has the `temperature` defect (its LLM path fails).
- A rollback would not change the Neptune cost gate (a Terraform input).
- Whether revs 1 and 2 are still ACTIVE is not in evidence.
- After any rollback, a human sets `image_tag` in `infra/terraform/runtime/env/dev.tfvars` to the rolled-back SHA in a reviewed change.
