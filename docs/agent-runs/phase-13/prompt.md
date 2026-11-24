Use the infra-engineer agent to create or finalize the source-controlled automation under scripts/ and any optional GitHub Actions workflows that call those scripts.

  Required scripts or equivalent commands:                                                                                                                                   

  1. scripts/check.sh
  - Validate agent constitution files and JSON configuration.
  - Run hook syntax checks.
  - Run scalafmt check, sbt Test/compile, sbt test, contract validation, schema validation, and shell syntax checks.
  - Run Terraform format and validate.
  - Exit nonzero on any failed gate.

  2. scripts/package.sh
  - Build Hadoop and Spark artifacts.
  - Build required service images.
  - Record checksums and image tags derived from the Git commit SHA.

  3. scripts/plan.sh
  - Run Terraform plan for the selected environment.
  - Record plan file, plan checksum, commit SHA, target account and Region, and a summary of add, change, destroy, IAM, and stateful-resource actions.
  - Never apply automatically.

  4. scripts/deploy.sh
  - Refuse a dirty tree.
  - Require an explicitly approved plan checksum or the documented human-approval mechanism.
  - Apply or invoke the approved deployment path exactly as documented.
  - Record deployed image digests and revisions.

  5. scripts/smoke-test.sh
  - Check health and readiness.
  - Run a bounded researcher query.
  - Fetch evidence for at least one returned claim.
  - Verify idempotency and one expected error path.

  6. scripts/run-bounded-pipeline.sh
  - Run or submit the approved bounded Hadoop and Spark pipeline.
  - Record dataset snapshot, run IDs, configuration, and output locations.

  7. scripts/run-experiment.sh or an equivalent manifest-driven command
  - Execute only approved experiment manifests.
  - Record commit SHA, resource limits, start and end times, Region, and metric locations.

  8. scripts/archive-evidence.sh
  - Gather test reports, plan checksum, image digests, run manifests, selected CloudWatch metric exports, experiment outputs, and release metadata into a versioned evidence directory or approved S3 prefix.

  9. scripts/cleanup.sh
  - List resources targeted for removal.
  - Require the documented human confirmation for destructive actions.
  - Preserve required state, logs, or final reports according to the cleanup policy.

  Automation requirements:
  - Bash strict mode or an equivalently strict scripting language configuration.
  - No secrets in source control or command output.
  - Timeouts on cloud operations.
  - Retry only safe idempotent actions.
  - Greppable step markers and explicit exit codes.
  - Commands must work from a clean checkout after documented prerequisites are installed.
  - Optional GitHub Actions may call these scripts, but the scripts remain the authoritative reproducibility interface.

  Run every non-destructive script in the bounded non-production environment.
  Report command lines, required environment variables by name, human approval points, generated evidence, and rollback behavior.

  Additions and overrides for this phase:
  - Skip the GitHub Actions workflows.
  - You have no credentials: no AWS calls, terraform plan or apply, Docker, or live Anthropic/Voyage calls.
    This overrides "Run every non-destructive script": validate with bash -n, shellcheck and any dry-run path
    that touches nothing external. The human runs the scripts and reports back. In your report, say who ran
    each script.
  - The Phase 12 scripts under infra/scripts (deploy/plan.sh, deploy/deploy.sh, smoke/smoke-test.sh,
    rollback/rollback.sh, cleanup/cleanup.sh, pipeline/run-bounded-pipeline.sh) are reviewed and stay
    authoritative. The scripts/*.sh files are thin entry points that delegate to them with the same flags and
    refusals, and add only what is missing. Do not copy logic or weaken a refusal.
  - Fold in the Phase 12 gate open items: (1) the query-route throttle can be bypassed through route-name
    variants (fix in infra/terraform/runtime, no plan, the human re-plans); (2) deploy.sh skips the image
    provenance check when the SHA tag already exists in ECR; plus the nits: the rollback.sh jq message and the
    redundant image_tag precondition.
  - deploy.sh never runs terraform apply (the guard blocks it). The documented approved path is: the human's
    plan checksum is the approval, deploy.sh refuses without it and prints the exact
    `terraform apply <plan file>` command for the human to run outside Claude Code.
  - smoke-test.sh: the bounded query makes live LLM calls, so put it behind an explicit flag and document its
    cost. Read the API from the service module. Never print the API key.
  - run-experiment.sh: define "approved" as an explicit approval field in the manifest and document the format.
    Run records and times go to a directory outside the repo, never into repo files.
  - archive-evidence.sh: write outside the repo (~/scholarchain-data/evidence/<sha>/), never to S3 unless the
    human passes an explicit flag. Redact account IDs, ARNs and IP addresses in anything copied.
  - cleanup.sh delegates to infra/scripts/cleanup/cleanup.sh: it writes a destroy plan and never destroys. The
    human running the destroy command it prints is the documented confirmation. It never touches the storage
    stack, S3 data or vectors.
  - scripts/run-bounded-pipeline.sh and scripts/run-experiment.sh are human-run and in no agent's bash_allow.
    Do not report BLOCKED-ON factory-engineer for a fence entry for them; list it as an open item.
  - Before reporting, hand the diff to the code-reviewer. One repair cycle is pre-approved. Save every report
    (agent-report.md as the orchestrator's, plus each agent's and final-report.md) as files in the scratchpad,
    in the 14-label contract, with no dates or clock times.