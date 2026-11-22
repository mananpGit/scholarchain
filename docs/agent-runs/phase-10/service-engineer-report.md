STATUS: COMPLETE (offline, LOCAL/FIXTURE)
  OWNER: service-engineer
  WORK ORDER: Phase 10 REST microservices in modules/services (Scala 3, JDK HttpServer, upickle) over rag's CollaborationWorkflow and storage's request-path ports, in three passes:
    - the initial build;
    - fix round 1 (M1, M2, m1 to m10);
    - fix round 2 (MJ-1, m-1 to m-10, and the QueryAudit factory wiring).
    Writes were confined to modules/services. Nothing was committed.
  FILES CREATED (all under modules/services/src/):
    - main/scala/scholarchain/services/api/{ApiError, ServicesApp}.scala
    - main/scala/scholarchain/services/app/{AuditWiring, Auth, DisplayPolicy, EvidenceService, ExplainService, GraphService, Health, Idempotency, Ids, JobRuntime, Jobs, Metrics, QueryService, Resilience, SourcePaths}.scala
    - main/scala/scholarchain/services/http/{Http, JdkHttpServer, Router}.scala
    - main/scala/scholarchain/services/runtime/{LocalObjectStore, SecretKeyLookup, ServicesRuntime}.scala
    - test/scala/scholarchain/services/{AuthAndHealthSuite, ErrorModelSuite, GraphApiSuite, JdkHttpServerSuite, LifecycleSuite, QueryApiSuite, ResilienceSuite, RuntimeSuite, ServicesFixtures}.scala
    - test/scala/scholarchain/services/app/{ReviewFixSuite, ReviewRound2Suite}.scala
    - test/resources/logback-test.xml
  FILES MODIFIED: deleted modules/services/src/main/scala/.gitkeep and modules/services/src/test/scala/.gitkeep.
  COMMANDS RUN:
    - `sbt -Dsbt.server.autostart=false -batch services/compile` (exit 0 after each pass).
    - `sbt … services/scalafmt services/Test/scalafmt services/test`: 62, then 79, then 93 passed.
    - `sbt -Dsbt.server.autostart=false -batch check` after each pass: exit 0 each time, with 2,319, then 2,341, then 2,361 tests. The final run took 890 s and logged to <scratchpad>/check-fix2.log.
    - Read-only grep, sed, find and git status.
  TEST RESULTS (final, after the gate-round review fix round): services 118 passed, 0 failed. The full `sbt check` exited 0 with 2,386 tests, logged to <scratchpad>/check-gate2.log.
    | Suite | Tests |
    |---|---|
    | ExamplesContractSuite | 17 |
    | ReviewFixSuite | 16 |
    | QueryApiSuite | 15 |
    | TraceIdSuite | 5 |
    | GateReviewSuite | 3 |
    | ResilienceSuite | 13 |
    | GraphApiSuite | 9 |
    | AuthAndHealthSuite | 8 |
    | ReviewRound2Suite | 8 |
    | LifecycleSuite | 7 |
    | RuntimeSuite | 7 |
    | JdkHttpServerSuite | 5 |
    | ErrorModelSuite | 5 |
    The m-2 symlink test ran; it was not skipped.
  VALIDATION RESULTS:
    - checkModuleBoundaries and checkRuntimeIsolation pass.
    - checkServicesRuntimeClasspath passes: no Netty, Apache HTTP, DuckDB or STS.
    - No dependency or build file changed.
  ASSUMPTIONS:
    - Single instance (final-report.md, section 7).
    - "Fails without the fix" is argued from each test's construction against the old code path, not shown by reverting the fixes.
  RISKS:
    - Security-relevant items are listed in final-report.md.
    - The overflow pool can drop an exchange when it is also full (counted).
    - The embedding key can be served up to 10 min stale.
    - One minor review finding is open: the LocalObjectStore and SnapshotLoader.fromLocal check-then-read race and unbounded read.
  MANUAL ACTION REQUIRED: human security approval (given) and commit.
  BLOCKED-ON OWNER: infra-engineer (Phase 12: QueryAudit table, IAM, secrets, exposure).
  BLOCKED-ON EVIDENCE: a live QueryAudit write, Secrets Manager, S3 snapshot, Neptune, Anthropic and Voyage calls, and deployment.
  NEXT GATE: human commit, then Phase 12.

Design decisions:
- HTTP server: JDK com.sun.net.httpserver. A front pool handles ops routes; a bounded API pool handles everything else; an overflow pool answers 503 when the front queue is full. No handler runs on the dispatcher thread.
- Idempotency:
  - One submitLock covers lookup, submit and record write.
  - The fingerprint is a SHA-256 of the normalised request.
  - 410 IDEMPOTENCY_RESULT_EXPIRED when the job has been evicted.
  - Records are never evicted while live; a full store returns 503.
- Jobs:
  - The timeout runs from submission.
  - A queued timeout frees its slot and is breaker-neutral.
  - Watchdogs are cancelled on finish.
  - The first terminal transition wins.
- Circuit breaker: permits carry a generation and a trial flag, so only the trial's own permit resolves the half-open state.
- Audit:
  - AuditWiring has three states: NotConfigured, ConfiguredNotWired and Wired.
  - When not Wired, queries are refused before any workflow work and readiness is false.
  - When Wired, the store comes from RequestPathReads.queryAudit.
- Display:
  - Excerpts are double opt-in, scrubbed, then fenced, with the fence re-checked.
  - F3 names are omitted through rag's UntrustedText screens.
  - Clients get logical source paths instead of s3:// URIs.
- Runtime:
  - Resources.guarded closes everything built if a later step fails.
  - Snapshot failures have their own messages (FailureKinds.snapshot).
  - A LocalObjectStore with toRealPath confinement replaces storage.fakes for local snapshots.
- Keys:
  - The API key is held as a SHA-256 digest and compared in constant time; it is refreshed every 5 min.
  - The embedding key uses SecretKeyLookup: stale-while-revalidate, interruptible single-flight, and a 30 s negative cache.

Gate fix round (the fourth pass; criteria 2 and 4; no review round after it):
- Error model:
  - `ApiError.toJson(requestId, traceId)` adds `traceId`, and the error schema is now scholarchain-error.v2.
  - `ApiResponse.error(e, requestId, traceId)` carries it.
  - Router.exchange stamps both IDs onto every error body (routed errors, `refuse`, the API-pool and overflow 503s), equal to X-Request-Id and X-Trace-Id.
  - ServicesApp `fail` and QueryViews.result pass the traceId.
  - QueryApiSuite and AuthAndHealthSuite were updated for v2 and the per-request traceId.
- TraceIdSuite (4 tests):
  - "401, 400, 404, 405, 413 and 422 carry equal body and header trace IDs"
  - "503 AUDIT_UNAVAILABLE, 503 CIRCUIT_OPEN, 503 CAPACITY_EXHAUSTED and 410 carry trace IDs"
  - "a valid client X-Trace-Id, or a W3C traceparent, reaches both header and error body"
  - "the real JdkHttpServer's overflow and API-pool 503s carry the client trace ID" (real loopback server)
- Examples:
  - 12 files under modules/services/src/test/resources/examples/.
  - Checked by ExamplesContractSuite (15 tests: layout, 12 per-example matches, matcher strictness, no-secrets scan).
  - Layout and placeholders are documented in modules/services/README.md.
- Commands:
  - `services/scalafmt services/Test/scalafmt services/test`.
  - ExamplesContractSuite run 3 times: 15/15 each time.
  - The first full `sbt check` exited 1 on an async-job race (QUEUED vs RUNNING). It was fixed by making the scenario deterministic (one worker, held by a blocker job), not by loosening the matcher.
  - The final `sbt -Dsbt.server.autostart=false -batch check` exited 0 (850 s).
- A temporary example-generator suite was run once and deleted; it is not in the tree.

Gate-round review fix round (the fifth pass; no review round after it):
| ID | Status | Fix | Test |
|---|---|---|---|
| MAJOR-1 | FIXED | Router.scala:103 stamps only when status >= 400 and the body has a top-level `error` object. 200 job views are untouched. | TraceIdSuite "review MAJOR-1: the 200 job view of a FAILED or TIMED_OUT job is never stamped" (exact key sets) |
| MAJOR-2 | FIXED | Jobs.scala `claim` (:151) and `publish` (:159); `start` refuses a claimed job (:126). JobRuntime.scala:159-170 runs claim, cancel timer, free slot, report (evidence index), publish, signal. A result that loses to the timeout fails its claim and indexes nothing. ExamplesContractSuite waits on `job.await`. | GateReviewSuite "MAJOR-2: evidence is indexed before the job is visible as SUCCEEDED", "MAJOR-2: a poller that sees SUCCEEDED can always fetch the job's evidence", "MAJOR-2: a workflow result that loses to the timeout indexes no evidence" |
| MINOR-1 | FIXED | TraceIdSuite.scala:102-180 replaces the sleeps with handshakes (runner started, `apiQueued == 1`, an `entered` latch, `frontQueued == 1`) and asserts that the held query started. The client executor is shut down in `finally`; JDK 17 HttpClient has no close(). Test accessors are at JdkHttpServer.scala:112 and 115. | TraceIdSuite "the real JdkHttpServer's overflow and API-pool 503s carry the client trace ID" |
| MINOR-2 | FIXED | ExamplesContractSuite.scala:321 scans every raw body, text and header for the API key, the secret ID, AKIA/ASIA shapes, `arn:`, `s3://`, host names, `UNTRUSTED_` and system-prompt prefixes. The committed-file scan is kept. | ExamplesContractSuite "review MINOR-2: the real, un-normalised responses and headers hold no secrets or prompts" |
| MINOR-3 | FIXED | Typed placeholders; cross-field ID agreement; `<timestamp>` checked with Instant.parse. Examples regenerated. | ExamplesContractSuite "review MINOR-3: IDs agree across fields and links; timestamps are real instants" |
| Nit: required traceId | FIXED | ApiError.scala:75, Http.scala:88, QueryService.scala:409 (no defaults; ErrorModelSuite updated). | compile and existing suites |
| Nit: README table blank line | FIXED | README.md:59 | n/a |
| Nit: README scenario note | FIXED | README documents the cursor prefetch, the blocker job, evidence.json's three `<query-id>` entries, and the typed placeholders. | n/a |
| Date in the ApiError comment | REMOVED | ApiError.scala:90 now reads "v2 (Phase 10 gate round): …" | n/a |
Commands:
- `services/compile` exit 0.
- `services/scalafmt services/Test/scalafmt services/test`: 118 passed.
- `sbt -Dsbt.server.autostart=false -batch check` exit 0, 849 s, 2,386 tests.
A temporary example generator was run once and deleted.

The full route table, status mapping, timeout policy, pools, dependency graph, auth method and documented limits are in final-report.md, sections 1 to 7. The per-finding fix table is in review-and-fixes.md.
