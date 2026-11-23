# Phase 11 AWS evidence summary

Label: REAL-AWS (human-run, bounded). Raw logs and JUnit XML are kept outside the repository. No account IDs,
ARNs, endpoints, bucket names or secrets appear here.

## Read-only suite (A0-A4): 5 passed, 0 failed, 0 skipped
First run (before the cycle 1 and 2 changes, profile not recorded): 4 passed (A1-A4).
- Every configured vector index exists with the configured dimension and metric.
- Top-3 hits decode, carry one model version (voyage:voyage-4-lite:1024) and have unique keys.
- Each hit's text object is at most 64 KiB and matches its stored SHA-256.
- A ResearcherMetricCache read through the request-path client returns a typed result.
Rerun on the final code under the Phase 8 loader role: 5 passed (A0-A4), 0 failed, 0 skipped. The tightened suite
requires the expected model version and fails on an empty index. Run under the bounded-write integration role, A3
and A4 correctly fail with AccessDenied, because that role has no read access to the text objects or the metric
cache. A read-only role for this suite is a Phase 12 item.

## Bounded storage integration suite (A5): 3 passed, 1 skipped
- The skipped test is the Neptune test (no cluster exists until Phase 12).
- The suite removed its own run-tagged items. The saved log shows its cleanup deleting 3 vectors from the live
  ResearcherProfile index. The live vector count is 3,982, equal to the Phase 8 count, so no test vectors remain.
  A key-level check was not possible: that run predates the key logging added in cycle 1 (open item).
- A5 was not rerun after the cycle 1 and 2 changes. It now needs a dedicated test index or an explicit opt-in.

## Findings
No live adapter defects were found. The 12 intentional test failures were code defects that the live data
neither confirmed nor contradicted. They are fixed (see repair-cycle-1-report.md and repair-cycle-2-report.md).

## Not verified (needs Phase 12 resources)
Runbook section B: Neptune, the QueryAudit table, the API-key secret, the deployed service, live planner and
synthesis calls, CloudWatch log redaction, readiness against the deployed service, vector-store failure
handling. These move to the Phase 14 AWS window.

## Evidence rule
Record a REAL-AWS result only after checking that the JUnit XML shows a non-zero suite count and skipped="0".