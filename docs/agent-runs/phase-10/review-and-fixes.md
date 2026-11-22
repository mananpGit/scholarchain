STATUS: COMPLETE (code review; final phase-wide verdict APPROVE, 0 blocker, 0 major, 1 minor open); live evidence BLOCKED-ON the AWS window
  OWNER: code-reviewer (read-only); fixes by their owners as listed
  WORK ORDER: The three phase-wide code-reviewer rounds on the uncommitted Phase 10 tree, the two human-authorized fix rounds between them, and how each finding was closed.
    - Human instruction: stop after the first round that is not APPROVE and list the findings.
    - The human then authorized exactly one fix round and one review round, twice.
  FILES CREATED: none (the reviewer is read-only)
  FILES MODIFIED: none by the reviewer. Fix files are listed in final-report.md and the specialist reports.
  COMMANDS RUN:
    - Reviewer: none (Read, Grep and Glob only; the GitHub MCP server did not connect).
    - service-engineer ran `sbt -Dsbt.server.autostart=false -batch check` after each build or fix round. The orchestrator read each log's "Passed: Total", markTestRun and EXIT lines.
  TEST RESULTS (LOCAL/FIXTURE; every run exit 0, 0 failed, 0 errors):
    - Before round 1: 2,319 tests (core 635, services 62, others unchanged).
    - After fix round 1: 2,341 (core 640, services 79).
    - After fix round 2 (final tree): 2,361 (core 640, storage 422, services 93), 890 s.
  VALIDATION RESULTS:
    - Final verdict: APPROVE.
    - APPROVE scope:
      - The reviewer read code only and did not run sbt.
      - The test evidence is the final sbt log (EXIT=0, 2,361 tests, 0 failed), which the reviewer read.
      - No git diff was available. Every Phase 10 services file is untracked, so the reviewer judged the current files.
      - KvQueryAuditStore was not re-read in the final round; its create-once semantics rest on storage's docs and QueryAuditFactorySuite.
      - "Fails without the fix" was argued from each test's construction, not shown by reverting the fixes.
  ASSUMPTIONS: the final log was produced from the current working tree.
  RISKS: one minor finding open (m-2 residual, below). No secret scanner was run.
  MANUAL ACTION REQUIRED: human secret scan and commit.
  BLOCKED-ON OWNER: none for review. Optional: service-engineer for the open minor.
  BLOCKED-ON EVIDENCE: none for review. The live items are in final-report.md.
  NEXT GATE: human commit.

--- Round 1: REQUEST CHANGES (0 blocker, 2 major, 10 minor) ---
Scope: the modules/core config changes and all of modules/services.
Verified sound in this round:
  - routes;
  - server-generated IDs;
  - typed errors;
  - REQUEST_ID_REUSED -> 409 and not charged to the breaker;
  - workflow settings from `WorkflowSettings.forRequestPath(loaded rp)`;
  - timeout check against the built settings;
  - no service retry of the workflow;
  - API key as a digest with a constant-time compare;
  - no secrets in logs or responses;
  - excerpt double opt-in and F3 omission on all paths;
  - module boundaries;
  - the changed core test ("reference.conf alone loads…") is not weakened.
| ID | Finding | Fix (fix round 1, service-engineer) |
|---|---|---|
| M1 | Two concurrent first requests with one Idempotency-Key both ran the workflow: reservation and job registration were not atomic. | One submitLock covers lookup, submit and record write. ReviewFixSuite "M1: …exactly once": 24 threads, one workflow call. |
| M2 | CallerRunsPolicy ran handlers on the JDK dispatcher thread; held sync queries could block /healthz. | Front pool answers ops routes inline; bounded API pool; 503 CAPACITY_EXHAUSTED. JdkHttpServerSuite "review M2". |
| m1 | A retry after job eviction re-ran the non-idempotent workflow. | 410 IDEMPOTENCY_RESULT_EXPIRED; a full store refuses new keys with 503. |
| m2 | A retry could be handed a job whose submit was refused. | Job and record are registered only after the executor accepts. |
| m3 | Queued jobs did not time out until dequeued, and a backlog charged the breaker. | Timeout from submission; BreakerSignal.Neutral. |
| m4 | Job eviction stalled behind a running job and could leak entries. | Single-lock JobRegistry rewrite. |
| m5 | Weak tests: late result, error mapping, idempotency. | Tests rewritten to assert what their names say. |
| m6 | Explain `auditAvailable` was true even when the audit write failed. | Now `response.exists(_.auditWritten)`. |
| m7 | A local snapshot IO error crashed startup with a stack trace. | Typed errors; ServicesMain.startup. |
| m8 | Raw s3:// URIs reached clients. | Logical paths (SourcePaths), plus a Router scrub. |
| m9 | The embedding-key cache had a stampede and no failure caching. | Single-flight and negative TTL. |
| m10 | Production code used storage.fakes.InMemoryObjectStore. | New read-only LocalObjectStore in services. |
Also in fix round 1 (domain-engineer):
  - Optional key `storage.dynamodb.tables.query-audit` (env SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT; `CHANGE_ME` = unset).
  - A FieldReader fix: a wrong-typed text value now gives one WrongType error, not two.
  - Readiness no longer hard-codes false.
Live wiring of the audit store was BLOCKED-ON storage-engineer: there was no audit-only public factory.

--- Round 2: REQUEST CHANGES (0 blocker, 1 major, 10 minor) ---
Verified fixed: M1, M2 and m1 to m10, each with a test.
| ID | Finding | Fix (fix round 2) |
|---|---|---|
| MJ-1 | With no audit table, the instance reported ready, yet every query ran the full workflow (LLM and embedding spend) before 503 AUDIT_UNAVAILABLE, charged the breaker, and made readiness flap. | Refused before any workflow work, with no breaker charge; /readyz is not ready unless the audit is Wired. ReviewFixSuite "MJ-1: …" (runner calls 0, breaker Closed). |
| m-1 | The s3:// scrub after fencing could rebuild the fence word (`UNTRUSTEs3://abc/D_SEMANTIC_DATA`). | Scrub first, then neutral twice; a space fallback in SourcePaths. ReviewRound2Suite "m-1". |
| m-2 | LocalObjectStore followed symlinks out of the run directory. | toRealPath confinement. ReviewRound2Suite "m-2" (ran, not skipped). |
| m-3 | Watchdog timers were never cancelled. | Cancelled on finish. ResilienceSuite "review m-3". |
| m-4 | A queued timed-out job kept its queue slot. | pool.remove on queued timeout. ResilienceSuite "review m-4". |
| m-5 | A queued job's Neutral signal could clear another job's half-open trial. | BreakerPermit with generation and trial flag. ResilienceSuite "review m-5". |
| m-6 | The embedding-key refresh blocked all callers, and waiters were not interruptible. | Stale-while-revalidate; interruptible single-flight future. ReviewRound2Suite "m-6" (2 tests). |
| m-7 | Snapshot failures were labelled "invalid secret ID or value". | FailureKinds.snapshot messages. ReviewRound2Suite "m-7". |
| m-8 | A full front queue dropped the exchange unclosed. | Overflow pool answers 503 with Connection: close. ReviewRound2Suite "m-8". |
| m-9 | The RuntimeSuite readiness test asserted nothing about readiness. | It now asserts /readyz 503, not-ready, and runner calls 0. |
| m-10 | Already-built clients were not closed on a later startup failure. | Resources.guarded, reverse-order close, BindException included. ReviewRound2Suite "m-10" (2 tests). |
Also in fix round 2:
  - storage-engineer: public `RequestPathReads.queryAudit(aws, table, requestPath, env)`, with QueryAuditFactorySuite (6 tests).
  - service-engineer: wired the factory in ServicesRuntime. The port is registered for close at shutdown and on failure.

--- Round 3 (final authorized): APPROVE (0 blocker, 0 major, 1 minor) ---
Verified fixed:
  - MJ-1;
  - m-1 and m-3 to m-10;
  - the QueryAudit wiring: the client is built only through storage factories, and inputs are validated without echoing values. Services adds no retry.
Also re-checked: the standing requirements and the ownership and boundary audit (PASS).
m-2 is only partially fixed; the residual is open:
  - Minor (service-engineer): LocalObjectStore.scala lines 40 and 52-58 (head at 45-50), and SnapshotLoader.fromLocal (ServicesRuntime.scala lines 149-151).
    - Check-then-read race: the real path is checked, but the unresolved path is read, and that read follows symlinks again.
    - Unbounded read: `readAllBytes` ignores the size check, so a link to an endless device can cause an OutOfMemoryError that escapes the catch.
    - Impact: LOCAL only. It needs write access to the run directory, and the SHA-256 manifest check rejects foreign content.
    - Fix direction: read through the resolved real path or with NOFOLLOW_LINKS, and through a bounded stream.
  - Left open by the human's "no more rounds" instruction.

--- Gate check and gate fix round (after the APPROVE; no review round) ---
The orchestrator's read-only gate check (Phase 10 gate criteria 1 to 5) found:
  - 1 (routes embed no retrieval algorithms): PASS.
  - 3 (health checks expose no secrets): PASS.
  - 5 (an end-to-end API test reaches an evidence-backed answer): PASS.
  - 2 (error responses include trace IDs): PARTIAL. X-Trace-Id was set on every response, but the error body had no traceId and no test checked it on an error.
  - 4 (request/response examples match contract tests): PARTIAL. No example files existed.
The human authorized one small service-engineer round and no code-reviewer round:
  - Criterion 2:
    - The error body now carries traceId (schema scholarchain-error.v2), equal to X-Trace-Id, on every error path.
    - TraceIdSuite (4 tests) covers 401, 400, 404, 405, 413, 422, 503 AUDIT_UNAVAILABLE, 503 CIRCUIT_OPEN, 503 CAPACITY_EXHAUSTED and 410, plus client X-Trace-Id and traceparent propagation, and the real JdkHttpServer's overflow and API-pool 503s.
  - Criterion 4:
    - 12 example files are under modules/services/src/test/resources/examples/.
    - ExamplesContractSuite (15 tests) sends each one through ServicesApp.handle and requires equal status, key sets, types and stable values, after placeholders are normalised.
    - The suite proves its matcher is strict and scans the examples for secrets, IDs and ARNs. modules/services/README.md documents it.
  - Evidence: `sbt -Dsbt.server.autostart=false -batch check` exit 0, 2,380 tests, 0 failed (services 112). The first run of the round exited 1 on an async-job race, which was fixed deterministically without loosening the matcher.
  - The orchestrator's read-only re-assessment then found criteria 2 and 4 PASS.

--- Gate-round review (read-only, scope: the gate-round change only): REQUEST CHANGES (0 blocker, 2 major, 3 minor, 5 nit) ---
Scope:
  - ApiError v2;
  - Router stamping;
  - TraceIdSuite;
  - the 12 examples;
  - ExamplesContractSuite;
  - the README note;
  - the v2 edits to QueryApiSuite and AuthAndHealthSuite (judged not weakened).
Confirmed sound:
  - no secrets or real IDs in the examples (the names are the synthetic fixture world);
  - a full key-set, type and array-order matcher at every depth;
  - trace IDs on every error path, including the overflow and API-pool 503s;
  - client trace input validated (charset and length, strict W3C traceparent), so no header or log injection and no s3-scrub interaction;
  - no v1 error-schema reference left;
  - the async QUEUED/RUNNING race fixed deterministically.
| ID | Finding | Fix (gate-round review fix round, service-engineer) |
|---|---|---|
| MAJOR-1 | Router stamped requestId/traceId onto any top-level `error` object, including the 200 `scholarchain-job.v1` body of FAILED and TIMED_OUT jobs (two unversioned fields). | Stamp only when status >= 400 and a top-level `error` exists. TraceIdSuite "review MAJOR-1: …never stamped" checks exact key sets for FAILED and TIMED_OUT jobs. |
| MAJOR-2 | The job became SUCCEEDED before its evidence was indexed. A client (and the examples test) could see SUCCEEDED and then get a 404 on the evidence; this was a production ordering bug. | The order is now claim, report (evidence index), publish, signal; a result that loses to the timeout fails its claim and indexes nothing. The examples test waits on the job's completion signal. GateReviewSuite (3 tests). |
| MINOR-1 | The TraceIdSuite real-server test ordered requests with Thread.sleep(200), its wait loop had no assertion, and its HttpClient was never closed. | Deterministic handshakes (queue-size accessors, a latch), an assertion that the held query started, and executor shutdown in `finally`. |
| MINOR-2 | The `<text>` normalisation could hide a leak, and the secrets scan covered only the committed files. | Every raw body and header is scanned for the API key, the secret ID, AKIA/ASIA, `arn:`, `s3://`, host names, `UNTRUSTED_` and prompt text. |
| MINOR-3 | `<id>` and `<stable-id>` were untyped, IDs were not checked across fields, and the timestamp regex accepted invalid instants. | Typed placeholders, cross-field ID agreement, and Instant.parse. Examples regenerated. |
| Nits | A `traceId = ""` default in three places; a missing blank line after the README table; the README did not mention the cursor prefetch or the blocker job; the HttpClient was not closed (covered by MINOR-1). | All fixed. |
Also removed at the human's request: the date in the ApiError schema comment.
Evidence: `sbt -Dsbt.server.autostart=false -batch check`, exit 0, 849 s, 2,386 tests, 0 failed (services 118), log check-gate2.log; the orchestrator read the "Passed: Total" and EXIT lines.
No second review round followed, by the human's instruction. These fixes have not been code-reviewed; their evidence is the sbt run and the tests named above.
