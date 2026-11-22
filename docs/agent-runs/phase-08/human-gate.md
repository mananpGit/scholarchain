# Phase 8 human gate

Decision: ACCEPTED
Accepted commit (Commit A, code, tests, runbook, agent reports): e8fdbfbd94c41b45349381bf0af1e775a091ba41
Evidence commit (Commit B, live-run evidence, final report, this gate): 1975d79bac83b6aed5015f3f143f19cb62d25eed

## Overview
This phase has 2 commits. Commit A is the code, tests, runbook and agent reports. Commit B is the
evidence from the live AWS and Voyage run, the final report and this gate. The live run happened
after Commit A and its provenance records Commit A as the git commit. The work order has been met
and the phase is accepted.

## Reports
The three agent reports (agent-report, storage-engineer-report, rag-engineer-report) were written
before the live steps and were left unedited, so they show BLOCKED-ON for the live evidence.
docs/agent-runs/phase-08/final-report.md shows the STATUS COMPLETE. The one deferred
item is the AWS cost before credits, which is read from Cost Explorer after its reporting delay.

## Decisions and exceptions
- Voyage key: read from the VOYAGE_API_KEY environment variable, loaded from an owner-only (mode 600)
  file outside the repo, only for the local human-run batch mains (SemanticIngestMain,
  SemanticSmokeMain). Deployed services must read keys from AWS Secrets Manager. Not a constitutional
  amendment.
- Bedrock: the professor approved Voyage and the Anthropic API. Bedrock configurability is deferred
  to focus on implementation. The embedding provider, model and dimension are config values, but
  only voyage is an accepted provider today; a config test (ConfigContractSuite) confirms that
  bedrock is rejected as a provider value. No Bedrock embedding client exists. Supporting Bedrock
  later needs a new adapter and allowing the provider value.
- Criterion 5 (exact counts, paths, components and bridge metrics come from the graph or metric
  stores, not vector similarity) is only partly covered offline. Phase 9 must enforce it: route to
  Neptune and DynamoDB, cite evidence-bundle sources, reject numbers supported only by vector
  excerpts (with adversarial tests), add a source for bridge metrics (bridgeScore is empty and the
  bridge.* config is CHANGE_ME), and run a live check.

## Cost
AWS: $2.91 month-to-date as shown on the AWS cost dashboard
Voyage: $0 charged (3,131,970 tokens, account total, within the 200M free allowance); list-price
equivalent about $0.06. Anthropic: $0 (Phase 8 has no Anthropic client; from code inspection, not a
console reading). Total so far: about $2.97.

## Code Work
Phase 8 built, in storage: profile-source extraction from the Phase 6 export, a manifest-driven
bounded embedding queue in S3, a content-addressed text store, the TextEmbedder port, the vector
ingestion driver and S3 Vectors writer with a RunLedger (6-hour lease), the StoragePorts runtime
factory, and the metadata check and latency sampler. In rag: semantic-document templates and
chunking, embedding model versioning, the Voyage client and VoyageTextEmbedder adapter, the
semantic-context format, and the two human-run mains SemanticIngestMain and SemanticSmokeMain (the
only two places allowed to read VOYAGE_API_KEY, under the approved secrets exception).
Final sbt check exit 0 with 1,752 tests and 0 failures, taken from the orchestrator's run; the
per-module split for storage and spark is partly inferred in the reports. Code-reviewer: four
rounds (REQUEST CHANGES, REQUEST CHANGES, APPROVE, APPROVE); final verdict APPROVE with no open
findings. Two docs-only runbook edits made after round 4 were not re-reviewed.

## Live Ingestion Run
Run after Commit A, following the runbook in docs/operations/phase-08-vector-ingestion-runbook.md,
with the live steps run by me. Result: 17,429 vectors, 88 of 88 shards, 0 rejected, ledger succeeded.
The first full invocation stopped when my exported AWS credentials expired. The failure could not be
recorded, so the run ledger stayed started and a re-run was refused until its lease expired. I re-ran
the identical command, which completed. The ledger was not edited.

## Results
| Check | Result |
| --- | --- |
| CLI counts, REAL-AWS (researcher-profile, community, paper, path, topic-institution) | 3,982 / 1,436 / 11,803 / 20 / 188, total 17,429 |
| vector-text objects | 17,429, one per vector |
| Re-run | alreadySucceeded, 0 embed calls, 0 written |
| Smoke | 6 passed, 0 failed, 2 skipped |
| Latency (3 of 5 indexes) | p50 about 100 ms, p95 146-216 ms |
| Text hash check | both sampled texts match their stored sha256 |

Details: docs/agent-runs/phase-08/vector-ingestion-evidence.md

## Open Items
1. AWS cost before credits: pending Cost Explorer.
2. The loader role lacks s3vectors:ListVectors, so the smoke's index counts failed; the CLI counts
   stand in. Fix in the Phase 12 Terraform.
3. Smoke anchors LS04 and LS05 are not in the ingested subset and were skipped. Fix: full-ID anchors
   from researcher-facts, or a GetVectors existence check.
4. Latency was sampled on 3 of 5 indexes; spot-checks cover paper-abstract and collaboration-path.
5. Document-level skip-unchanged is covered by offline tests only; the live re-run hit the
   alreadySucceeded path.
6. Profile-source provenance was not read back; its "rejected 0" is human-reported.
7. ProfileSourceMain does not validate --git-commit.
8. Runbook step 1 depends on untracked build output, so never run sbt clean.
9. Two runbook edits were not seen by the code-reviewer.
10. Gitleaks full-history scan: 6,018 generic-api-key findings, all false positives (public DBLP sample
    hashes and test data).
11. 10,800 vectors from the expired invocation is arithmetic only (no report was written).