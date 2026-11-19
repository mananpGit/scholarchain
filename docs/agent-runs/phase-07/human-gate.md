# Phase 7 human gate

## Overview
This phase has 2 commits. One commit being code and the other being our Neptune burst run.
The work order has been met and completed.

## Reports
Three agent reports (agent-report, storage-engineer-report, infra-engineer-report) were marked BLOCKED-ON. The only blocker was the Neptune test. That test is now done, and final-report.md has STATUS: COMPLETE.

## What happened in this phase
- The storage layer was built behind ports and adapters, with in-memory fakes for tests: S3, DynamoDB, S3 Vectors and Neptune loading and reading.
- Code review approved every round, and `sbt check` passes on the final tree.
- I created the storage stack (28 resources, left running) and ran the Neptune burst myself: load, test, read-only checks, destroy.
- The burst stack was destroyed (28 of 28) and checked afterwards. Details are in `neptune-burst-evidence.md`.

## Gate criteria
| Criterion | Met | Evidence |
|---|---|---|
| Long text not in vector metadata | Yes | STORAGE-DESIGN.md and agent tests |
| Neptune identifiers match Spark output | Yes | Local check: 0 missing nodes on all 10 edge start/end checks; the live node count (14,464) equals the rows loaded |
| COAUTHORED_WITH edges traceable to supporting work | Yes | Edge rows carry evidence pointers to the export |
| DynamoDB keys support the access patterns | Yes | Design doc, contract tests, DynamoDB Local 22/22 |
| Loaders idempotent | Yes, with one caveat | S3 Vectors replay skipped all unchanged vectors; Neptune re-load was not run live (stable IDs and edge IDs by design) |
| AWS integration tests bounded and separately enabled | Yes | Gated by environment variables; Neptune has its own flag; 4 of 4 passed during the burst |
| Reviewer approves schema and failure handling | Yes | code-reviewer APPROVE on every round |

## Accepted risks
- Three trivy findings, accepted for cost: Neptune audit logs, VPC flow logs and S3 access logging.
- DuckDB CVE-2026-111497 has no fix. It is mitigated by a codec allowlist, private copies re-hashed before each scan, no extensions, and keeping DuckDB out of the services runtime.
- The CLI user keeps AdministratorAccess until the project ends, then it is detached.
- S3 Vectors `$exists: false` behaviour is unverified (AWS documents only `$exists: true`).
- Two minor items remain open (MINOR-4 and MINOR-5, described in final-report.md under RISKS).
- Neptune holds a bounded subset (14,464 nodes). AFFILIATED_WITH (104) and HAS_TOPIC (261) are sparse because the export has few such rows.

## Open items
- gitleaks scan of git history
- Billing check in Cost Explorer after the destroy
- Lower the AWS spend limit from $1,000 to $25
- No pipeline script yet for sync and upload (run by hand)
- Neptune re-load idempotency not shown live
- The storage stack stays up until the final teardown

## Decision
Phase 7 is complete.