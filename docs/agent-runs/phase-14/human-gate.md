# Phase 14

Decision: ACCEPTED, with one criterion PARTIAL (grounded answer, carried to Phase 15)

Accepted commit: 77d33763eb9982d3ad972d59fb4a02738989756b

## Overview
Phase 14 applies the runtime stack and deploys the services image to the dev environment through human approval. I ran every AWS-facing step that changes anything (plan, apply, push, roll, smoke) with the approved scripts, because agents hold no credentials by policy; the deploy-engineer verified the live state read-only and wrote the deployment report and release record from the evidence. Two defects found during the live run were repaired in-phase: the Anthropic API rejecting the temperature parameter (fe65a3a, reviewed by the code-reviewer) and a service-discovery plan drift (77d3376, a human edit reviewed by diff only). The deployed image is the accepted commit.

## Criteria
1. Services are healthy and ready: PASS. readyz reports every check ok (api-key, workflow, query-audit, collaboration-snapshot loaded, llm configured, both circuit breakers closed). ECS shows revision 3 primary, rollout COMPLETED, 1 of 1 tasks running.
2. Deployed image digests match the commit: PASS. The running digest equals the registry digest for the tag 77d3376 (sha256:509fbf5c...), and the provenance check shows the image was built from 77d3376 on a clean tree, arm64 (manifest sha256:6ec105c1e145fcb00d2e9293916eea3fcab274cd784fc0e90712625104d28fe4). Scan by digest: 0 CRITICAL, 14 HIGH, 18 MEDIUM, 10 LOW, 1 UNDEFINED (base-image packages).
3. Smoke query returns an evidence-backed response using bounded fixtures or loaded sample data: PARTIAL. The paid smoke reaches the model against the loaded snapshot (4744 input and 1256 output tokens, claude-sonnet-5-5) and returns a response whose only claim cites an evidence ID (a paper-abstract vector hit from the loaded data). That claim is an unverified dataset excerpt, and the answer says no verified fact answers the question; 0 claims are verified. A question naming two researchers from the snapshot stops at the resolve stage with STORE_FAILURE, because name resolution reads the graph store and Neptune is off by design. A verified, evidence-backed answer is the first check of the Phase 15 Neptune live window.
4. No critical alarm remains active: PASS. All 10 dev alarms were OK, captured after both paid smokes.
5. Deployment report is archived: PASS. The deploy-engineer report and the release record are in records/ and in docs/agent-runs/phase-14, with the raw evidence outside the repository. The evidence archive for this commit is partial (no JUnit reports or manifest; open item 11).

Phase 13 carry-overs:
- Plan reproducibility (open item 7): PARTIAL. Two plans on commit dfd229f had different sha256 values (fb7f6821... and 572f6e53...) with identical resource contents, so checksums are not byte-identical. The checksum approval is per plan file, not per content.
- README reproduction uses the same scripts (criterion 5): PENDING (Phase 17). The deployment report has the executed runbook with the manual steps marked.

## Results
- Runtime stack applied in dev: 84 resources (52 base and 32 gated: NAT, ingress, service). Apply 1 was split into 48 and 4 after the IAM trust-principal error.
- Stage4 plan: sha256 314cb8f8937ff256bca542a3d023a7245f7f2ff2ff9735ba3b1b7f89a6b063ef, 1 to add, 0 to change, 1 to destroy (the task definition only).
- Final state: revision 3, image 77d3376, 1 of 1 running, all alarms OK.
- Paid smoke cost: about 0.02 USD per query. AWS spend to date about $3.95, but this is when I checked the console, expect some lag.
- Evidence outside the repository under ~/scholarchain-data (plan, deploy, smoke, package, transcripts, alarms, smoke4 job and graph-neptune-off results).

## Human decisions
- The human ran every step that changes AWS; the deploy-engineer ran only the read-only verify and the free smoke, using the human's default AWS profile for that window. The credential gap is item 12 below; the mitigation is that agent windows start with AWS_SHARED_CREDENTIALS_FILE and AWS_CONFIG_FILE set to /dev/null and live commands run in a separate window.
- Accepted the 14 HIGH base-image findings for dev, with a follow-up to bump the base image and rescan.
- Repaired the temperature defect in-phase (fix-01, fe65a3a) and the service-discovery drift (77d3376, ignore_changes on health_check_custom_config). The 77d3376 change was a human edit reviewed by diff, not by the code-reviewer.
- Rebuilt and pushed the image at HEAD instead of bypassing the roll guard.
- Corrected the smoke evidence-wrong-key expectation (b57d634) after the deployment.
- Left the dev service running between sessions (about 0.10 USD per hour estimated); Neptune, EMR and the other expensive switches stay off until the live window.
- Owner of scripts/ is the infra-engineer.

## Open items
1. Push stage always stops with exit 4 at the image scan (scan by tag fails on an image index); scan by digest is done by hand. Script fix needed.
2. 14 HIGH base-image findings accepted; base-image bump and rescan.
3. Dockerfile InvalidDefaultArgInFrom warning (JAVA_RUNTIME_IMAGE, line 19).
4. DEBUG-level logging noise in the container.
5. An LLM 400 returns a 200 PLAN_INVALID answer and does not trip the query breaker (Jobs.scala:80).
6. Flaky ServicesAdversarialSuite test 20 (a race at JobRuntime.scala:231).
7. The smoke claim check passes an answer whose only cited claim is unverified; it should require a verified claim or an explicit abstention.
8. rollback.sh --previous picks revision 2, which never served traffic; name the revision with --to-revision.
9. The roll stage requires the image tag to equal HEAD, so any commit before a roll forces a rebuild.
10. A verified-claims answer needs Neptune; demonstrate it in the Phase 15 live window.
11. archive-evidence.sh scans whole target trees and stalls; the archive for this commit is partial (no JUnit reports, no manifest) and API Gateway hostname redaction was not confirmed. Plus Phase 13 item 3 (SHA256SUMS.tmp).
12. Agent sessions can reach AWS through the default profile unless started with the /dev/null exports; the fence is a guardrail, not a credential boundary.
13. Manual steps not in scripts (snapshot build, secrets, tfvars edits, scan-by-digest) must be in the README reproduction.
14. The 77d3376 infra change has no agent review; ask the code-reviewer to review it.
15. Fence follow-ups from Phase 13 remain open: mode_gated_scripts for scripts/run-bounded-pipeline.sh, a scripts/** row in docs/agents.md, and blocking scanners from reading plan files. Phase 12 open items 1 to 8 remain open.