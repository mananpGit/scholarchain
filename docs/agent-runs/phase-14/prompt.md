Use the deploy-engineer agent to deploy the exact approved ScholarChain commit and Terraform plan to the approved course environment.

  Requirements:
  - Refuse a dirty working tree.
  - Record commit SHA, plan checksum, target account, Region, and environment.
  - Execute only approved source-controlled deployment scripts.
  - Do not edit Terraform, scripts, or application source.
  - Wait for service stabilization with a bounded timeout.
  - Verify deployed image digests and task revisions.
  - Run smoke-test.sh.
  - On failure, collect evidence and follow the approved rollback policy.
  - Do not perform destructive data repair.
  - Return a deployment report with outputs, health status, smoke results, revisions, alarms, and any rollback action.

  Context and scope for this execution (this wins where it conflicts with the text above):
  the human already ran the push, plan, apply and roll stages and the earlier smokes with the
  approved scripts, because no credentials are present in the agent terminal. Say so in the
  report header and mark each human-run step. Commit 77d33763eb9982d3ad972d59fb4a02738989756b,
  env dev, region us-east-2, applied plan checksum
  314cb8f8937ff256bca542a3d023a7245f7f2ff2ff9735ba3b1b7f89a6b063ef.

  Evidence is under ~/scholarchain-data/ (evidence/, deploy/, plan/, smoke/, package/ for
  commits dfd229f, fe65a3a and 77d3376; the phase14-*.txt transcripts; phase14-alarms.json;
  phase14-fixes/). Build the executed runbook, the problem and fix timeline, the open items and
  the rollback section from them. Do not invent anything the evidence does not show.

  Do the verify phase and the free smoke test (--env dev) as needed, and rerun them if useful.
  Do not push, plan, apply or roll, and do not run any paid query. If verify or smoke fails,
  collect the evidence and stop; do not run a rollback unless the human asks you to. Describe
  the rollback policy and readiness in the report from the script header without running it.

  Put the executed runbook in its own section of the deployment report, as the ordered commands
  a reader would run to reproduce this deployment, with each step that is not done by a
  repository script marked MANUAL (for example the snapshot build, secret values, tfvars edits and
  the scan-by-digest checks).

  When complete, write records/deployments/** and records/releases/**, and give the deployment
  report for this phase (14-label contract, no dates, account IDs, ARNs or hostnames), saved to
  the scratchpad reports folder.

## Amendment
Amend the Phase 14 deployment report and the two records. New evidence files in
~/scholarchain-data/: phase14-smoke4-job.json, phase14-smoke4-result.json,
phase14-graph-neptune-off.json, phase14-smoke3-result.json. Corrections: (1) the failed second
paid smoke (named-researcher question) is explained: the job stopped at the resolve stage with
STORE_FAILURE because Neptune is off by design; the graph read endpoint fails the same way. Not an
incident. The first paid smoke reached the model and abstained with no verified claims. (2) The
10 alarm states were captured after both paid smokes. (3) State the revision-2 rollback finding as
an open item. No new AWS calls; edit only records/** and the scratchpad report.
