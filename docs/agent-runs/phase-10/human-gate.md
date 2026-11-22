# Phase 10 human gate

Decision: ACCEPTED

Accepted commit: hash recorded in commit.txt (this phase has one commit).

## Overview
Phase 10 is the REST service layer in modules/services. All results are LOCAL/FIXTURE
(in-memory fakes). Live proof will be checked in the consolidated AWS phases. All five gate criteria pass
offline, and the phase is accepted. Phase 11 is the repair loop and reviews this REST code.

## Decisions and exceptions
- Security approvals: API-key auth on /v1 routes and /metrics (key from Secrets Manager via SecretSource,
  only its SHA-256 kept, constant-time compare); unauthenticated /healthz and /readyz that return only fixed
  text, booleans and counts; no CORS; no rate limiting beyond the bounded thread pools (full pools return 503).
- Dataset excerpts are hidden by default and appear only when both the config flag and the per-request flag
  are set, fenced and marked unverified. Names that fail the screen are replaced with "[name not shown]".
- Clients get a logical sourcePath, never a raw s3:// URI.
- The service generates request and query IDs; a client-supplied requestId is refused.
- Single instance only: jobs, idempotency records, evidence and cursors are in memory, and the cursor
  signing key changes on restart.
- The error body is scholarchain-error.v2 and carries traceId next to requestId.

## Fix Rounds
Review round 1 found 2 major and 10 minor findings. The fix round closed all of them, and the second review
found 1 major (audit table unset) and 10 minor. The final round fixed those, added the audit-only storage
factory, and the final review returned APPROVE with no major findings. A small last round closed gate criteria 2 and 4. A narrow review of that gate-round change returned REQUEST CHANGES with 2 major, 3 minor and 5 nits. All were fixed, including a real production race (a job became SUCCEEDED before its evidence was indexed) and trace IDs being stamped onto 200 job-status bodies. Those
fixes had no second review; the evidence is the sbt run and the named tests (GateReviewSuite, TraceIdSuite, ExamplesContractSuite).

## Results
- sbt -Dsbt.server.autostart=false -batch check: exit 0, 2,386 tests, 0 failed, 0 errors (LOCAL/FIXTURE).
- Per-module totals as printed: core 640, storage 422, services 118, hadoop 361, entity-resolution 153, rag 435, spark 71, cross-module tests 186.
- Worst case for the REST timeout: the workflow's 65,000 ms. The REST and job timeout is 75 s, and startup is refused unless it exceeds the worst case of the settings actually built.

Gate criteria (all PASS, all LOCAL/FIXTURE; live checks come in the AWS window):
- Routes do not embed retrieval algorithms: PASS. Handlers validate, delegate and format only (api/ServicesApp.scala); retrieval, fusion, ranking and verification live in rag and are reached only through CollaborationWorkflow.
- Error responses include trace IDs: PASS. X-Request-Id and X-Trace-Id on every response and traceId in the error body. TraceIdSuite covers 401, 400, 404, 405, 413, 422, 503 and 410, and a real loopback server.
- Health checks do not expose secrets: PASS. AuthAndHealthSuite asserts the secret ID is absent from readiness, and the key provider keeps no value text.
- Request and response examples match contract tests: PASS. Twelve example files in modules/services/src/test/resources/examples/ and ExamplesContractSuite (15 tests), which sends each example request through the router and requires the real response to match on status, field names, types and stable values.
- At least one end-to-end API test reaches an evidence-backed answer using bounded fixtures: PASS. LifecycleSuite runs query, job, result, explain and evidence through the real rag workflow over fakes with a scripted LLM.

## Open Items
1. Local snapshot store: a symlink swapped in between the path check and the read could still be followed,
   and files are read without a size bound (LOCAL runs only; the SHA-256 check rejects foreign content).
2. A client that strictly rejects unknown fields would refuse the new traceId field (error schema v2).
3. Single instance, no rate limiting, no CORS, unauthenticated health endpoints (accepted above).
4. Phase 12 needs: the QueryAudit table and IAM, the API-key secret and read access, and the
   SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT and SCHOLARCHAIN_SERVICES_* settings.
5. Live steps pending the AWS window: a live run of the service, Anthropic and Voyage calls, the Docker image
   and deployment.
6. The gate-round fixes (trace-ID stamping rule, evidence indexed before SUCCEEDED, typed example placeholders) were not code-reviewed again; Phase 11's review covers them.