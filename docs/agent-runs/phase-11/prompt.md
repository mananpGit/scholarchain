Use the test-engineer agent on the complete ScholarChain repository produced through Phase 10.

  Add adversarial tests without modifying production code.                                                                                                                 

  Required categories:
  - Malformed and truncated DBLP XML.
  - Unicode normalization and confusable characters.
  - Duplicate and conflicting DOI records.
  - Common author names and reordered author lists.
  - Very large blocking groups.
  - Coauthor edges with unresolved or conflicting researcher endpoints.
  - Empty and disconnected graphs.
  - Distinct-degree, component, shortest-path, bridge, and k-core known-graph cases.
  - Large-team pair expansion and common-name researcher-resolution cases.
  - Missing topic, institution, abstract, or researcher-profile metadata.
  - Duplicate vector keys and stale model versions.
  - Prompt injection in title, abstract, and full-text chunks.
  - LLM malformed JSON and fabricated identifiers.
  - Unsupported answer claims.
  - Neptune timeout.
  - DynamoDB conditional-write conflict.
  - S3 Vectors throttling or transient failure.
  - Replayed workflow and idempotency.
  - API authentication, authorization, malformed bodies, and timeouts.
  - Logging redaction.
  - Configuration omissions.

  Run all tests that do not require live AWS. Run bounded AWS integration tests only under the approved profile.
  Leave any production defect exposed by a failing test. Report it to the owning agent instead of changing production code.
  Report exact test counts, failures, coverage by requirement, and residual risks.

  Context (read first):
  - Scope is the whole repository, every module and every phase. Each phase folder under docs/agent-runs/phase-NN/
    holds that phase's reports (agent-report.md, final-report.md or the per-engineer reports, whichever exist); use
    them to see what each module claims and what was left open.
  - Inventory the existing tests first. Map each required category to existing tests, and add only the gaps.
    Do not modify production code. A new test that exposes a production defect stays failing and goes to the
    owning agent; never weaken or delete a test.
  - Live AWS: do not run anything against AWS, Terraform, Anthropic or Voyage yourself. The human runs live steps.
    Write the bounded AWS integration tests as a runbook file in your scratchpad, split into two sections:
    (A) runnable NOW against resources that already exist (the S3 Vectors indexes, S3 objects and DynamoDB tables
    from the earlier live ingestion; check the earlier phase reports for what exists), and (B) needing resources
    from the Phase 12 Terraform (Neptune, QueryAudit table, API-key secret, service IAM). For each test: what it
    proves, prerequisites, the exact command or sbt invocation with placeholders for resource names, expected
    result, cost risk, cleanup, and where the evidence output goes. Keep section A's total cost small and say
    what it is. The human will run section A right after your report.
  - Label evidence by type (LOCAL/FIXTURE vs REAL-AWS); the runbook's results will be REAL-AWS.
  - Do not run sbt clean. Do not commit.
  - Also cover these known gaps: "1,234" parsed as two numbers; node order inside a path is not checked; stored
    names in the resolutions JSON are unscreened; the local snapshot store symlink race and unbounded read
    (LocalObjectStore, SnapshotLoader.fromLocal).

  Do only the test-engineer part. Stop after its report: sbt check (exact command, exit code, per-module counts;
  baseline 2,386 tests), failing tests by owner, the coverage-by-requirement table, the path of the runbook file,
  and residual risks. No dates, clock times, account IDs, ARNs or secrets in reports. Do not start the code review.