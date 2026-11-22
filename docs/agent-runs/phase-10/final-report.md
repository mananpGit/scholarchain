STATUS: COMPLETE (offline, LOCAL/FIXTURE); live evidence BLOCKED-ON the AWS window
  OWNER: orchestrator (main session)
  WORK ORDER: Phase 10, the ScholarChain REST microservices in Scala 3 (modules/services).
    - Built over rag's `CollaborationWorkflow.run(WorkflowRequest(requestId, question))`, which produces response schema collab-workflow-response.v2, writes audit v3 (QueryAudit, create-once), and runs verifier v9 and claim templates v2.
    - Services delivered:
      - Query API: POST /v1/query.
      - Jobs API: GET /v1/jobs/{jobId} and /result.
      - Evidence API: GET /v1/evidence/{evidenceId}.
      - Graph exploration: GET /v1/graph/nodes/{nodeId} and /neighbors.
      - Explain/audit: GET /v1/explain/{queryId}.
      - Operations endpoints: /healthz, /readyz and /metrics.
    - Supporting changes:
      - Configuration contract in modules/core (domain-engineer).
      - Audit-only QueryAudit factory in modules/storage (storage-engineer).
    - Everything is LOCAL/FIXTURE. No AWS, Terraform, Anthropic, Voyage or network call was made by any agent or by the orchestrator. The only exception is in-process 127.0.0.1 loopback servers inside tests.
    - No custom domain is assumed.
    - The orchestrator only routed work and authored no artifact. These reports were drafted in the session scratchpad at the human's request and are saved by the human.
  FILES CREATED:
    - modules/core/src/main/scala/scholarchain/core/config/ServicesConfig.scala
    - modules/storage/src/test/scala/scholarchain/storage/runtime/QueryAuditFactorySuite.scala
    - modules/services/src/main/scala/scholarchain/services/api/{ApiError, ServicesApp}.scala
    - modules/services/src/main/scala/scholarchain/services/app/{AuditWiring, Auth, DisplayPolicy, EvidenceService, ExplainService, GraphService, Health, Idempotency, Ids, JobRuntime, Jobs, Metrics, QueryService, Resilience, SourcePaths}.scala
    - modules/services/src/main/scala/scholarchain/services/http/{Http, JdkHttpServer, Router}.scala
    - modules/services/src/main/scala/scholarchain/services/runtime/{LocalObjectStore, SecretKeyLookup, ServicesRuntime}.scala
    - modules/services/src/test/scala/scholarchain/services/{AuthAndHealthSuite, ErrorModelSuite, GraphApiSuite, JdkHttpServerSuite, LifecycleSuite, QueryApiSuite, ResilienceSuite, RuntimeSuite, ServicesFixtures}.scala
    - modules/services/src/test/scala/scholarchain/services/app/{ReviewFixSuite, ReviewRound2Suite}.scala
    - modules/services/src/test/scala/scholarchain/services/{TraceIdSuite, ExamplesContractSuite}.scala (gate fix round)
    - modules/services/src/test/scala/scholarchain/services/app/GateReviewSuite.scala (gate-round review fix round)
    - modules/services/src/test/resources/examples/{query-request, sync-answer, async-job, job-status, job-result, evidence, graph-node, graph-neighbors, explain, error, healthz, readyz}.json (gate fix round)
    - modules/services/README.md (gate fix round: lists the example files, their layout and placeholders, and the test that checks them)
    - modules/services/src/test/resources/logback-test.xml
  FILES MODIFIED:
    - modules/core/src/main/resources/reference.conf
    - modules/core/src/main/scala/scholarchain/core/config/{ConfigKeys, ConfigLoader, ScholarChainConfig}.scala
    - modules/core/src/test/scala/scholarchain/core/ConfigContractSuite.scala
    - modules/storage/src/main/scala/scholarchain/storage/runtime/RequestPathReads.scala
    - modules/storage/src/main/scala/scholarchain/storage/runtime/CollaborationStoragePorts.scala (doc comment only)
    - Deleted: modules/services/src/main/scala/.gitkeep and modules/services/src/test/scala/.gitkeep
    - No build, infrastructure, constitutional or other-module file changed.
  COMMANDS RUN:
    - Orchestrator: read-only inspection (ls, grep, sed -n, find, git status --short, git diff --stat, all exit 0), and reading the sbt logs written by the agents.
    - Agents: `sbt -Dsbt.server.autostart=false -batch check` on the final tree of each round (all exit 0), plus module-scoped compile, scalafmt and test runs listed in the specialist reports.
    - The Stop hook ran `sbt check` on its own several times while agents were still mid-edit. Those runs failed on intermediate states:
      - a missing FieldReader.textList;
      - scalafmt on ServicesConfig.scala and ConfigContractSuite.scala;
      - services suites run against a half-edited tree.
      Each was resolved by the owning agent before its final gate. None reflects the final tree.
  TEST RESULTS (LOCAL/FIXTURE, final tree after the gate-round review fix round):
    - Command: `sbt -Dsbt.server.autostart=false -batch check`
    - Exit code: 0 (EXIT=0, 849 s, "markTestRun: all tests passed", 0 failed, 0 errors).
    - Log: <scratchpad>/check-gate2.log. The orchestrator read its "Passed: Total" lines.
    | Project | Tests | Change from Phase 9 (2,241) |
    |---|---|---|
    | core | 640 | +21 (services config contract and query-audit key) |
    | storage | 422 | +6 (QueryAuditFactorySuite) |
    | hadoop | 361 | unchanged |
    | entity-resolution | 153 | unchanged |
    | rag | 435 | unchanged |
    | spark | 71 | unchanged |
    | tests (cross-module) | 186 | unchanged |
    | services | 118 | new |
    | total | 2,386 | +145 |
    - The log prints the totals without project names, in the order 640, 422, 153, 361, 435, 71, 118, 186.
    - Unchanged projects were attributed by matching earlier totals. services is confirmed by its per-suite lines. core and storage are confirmed by their owners' module-scoped runs (core 640, storage 422).
    Services per-suite counts:
    | Suite | Tests |
    |---|---|
    | ExamplesContractSuite | 17 |
    | ReviewFixSuite | 16 |
    | QueryApiSuite | 15 |
    | ResilienceSuite | 13 |
    | GraphApiSuite | 9 |
    | AuthAndHealthSuite | 8 |
    | ReviewRound2Suite | 8 |
    | LifecycleSuite | 7 |
    | RuntimeSuite | 7 |
    | JdkHttpServerSuite | 5 |
    | ErrorModelSuite | 5 |
    | TraceIdSuite | 5 |
    | GateReviewSuite | 3 |
    - Count history across the phase: 2,257 (core config) -> 2,319 (first services build) -> 2,341 (fix round 1) -> 2,361 (fix round 2, the tree the final phase-wide review approved) -> 2,380 (gate fix round) -> 2,386 (gate-round review fix round). Every final run exited 0 with 0 failed.
    - In the gate fix round, a first `sbt check` exited 1: ExamplesContractSuite failed on the async-job example, because the 202 response's state could be QUEUED or RUNNING. service-engineer made the scenario deterministic: one job worker, held by a blocker job, so the 202 is always QUEUED. The matcher was not loosened.
  VALIDATION RESULTS: every step of the `check` alias passed:
    - checkModuleBoundaries ("9 projects, all edges allowed")
    - checkVersionLedgerSelfTest and checkVersionLedger
    - checkImagePins
    - checkRuntimeIsolationSelfTest and checkRuntimeIsolation
    - checkServicesRuntimeClasspath (no Netty, Apache HTTP, DuckDB or STS)
    - scalafmt checks
    - compile of all modules
    - all tests
    No new dependency was added. The HTTP server is the JDK's built-in `com.sun.net.httpserver`, and JSON uses upickle.
  ASSUMPTIONS:
    - Single instance (see Documented limits).
    - The QueryAudit table name comes from the environment (no concrete default), as with its sibling table keys.
  RISKS: security-relevant items, approved by the human at the end of the phase:
    - API-key auth on every /v1 route and /metrics.
    - Unauthenticated /healthz and /readyz.
    - No CORS and no rate limiting.
    - The HTTP thread model, which is a denial-of-service surface.
    - Dataset excerpts are shown only on double opt-in.
    - Stored names that fail the screen (F3) are omitted.
    - s3:// URIs are scrubbed from responses.
    - One minor finding remains open (below).
    - No secret scanner was run in Phase 10.
  MANUAL ACTION REQUIRED:
    - The human runs a secret scan, saves these reports, and commits.
    - Phase 12 items (below).
  BLOCKED-ON OWNER:
    - infra-engineer (Phase 12): see Phase 12 needs.
    - Optional: service-engineer for the open minor finding.
  BLOCKED-ON EVIDENCE: live AWS window. None of the following was done:
    - a live QueryAudit write;
    - Secrets Manager key resolution;
    - S3 snapshot load;
    - Neptune graph routes;
    - Anthropic and Voyage calls;
    - end-to-end latency;
    - assembly or Docker image build;
    - deployment.
  NEXT GATE: human commit, then the Phase 12 infrastructure, then the AWS window.

=== 1. Route table ===
| Method | Path | Auth | Handler | Success | Thread |
|---|---|---|---|---|---|
| GET | /healthz | none | HealthService.liveness | 200 | front pool (inline) |
| GET | /readyz | none | HealthService.readiness | 200, or 503 when not ready | front pool (inline) |
| GET | /metrics | API key | Metrics.render (Prometheus text) | 200 (route absent, so 404, when metrics are disabled) | front pool (inline) |
| POST | /v1/query | API key | QueryService.submit, then QueryViews | 200 answer / 202 job reference | API pool |
| GET | /v1/jobs/{jobId} | API key | QueryViews.job | 200 | API pool |
| GET | /v1/jobs/{jobId}/result | API key | QueryViews.result | 200 / 202 while running / the job's typed error | API pool |
| GET | /v1/evidence/{evidenceId} | API key | EvidenceService.lookup | 200 | API pool |
| GET | /v1/graph/nodes/{nodeId} | API key | GraphService.node | 200 | API pool |
| GET | /v1/graph/nodes/{nodeId}/neighbors | API key | GraphService.neighbors (edgeType, depth, limit, cursor) | 200 | API pool |
| GET | /v1/explain/{queryId} | API key | ExplainService.explain (audit fields only) | 200 | API pool |

Contract notes:
- Query request body: `{question, mode: auto|async, includeDatasetExcerpts, constraints}`. Any key in `constraints` is refused with 422 UNSUPPORTED_CONSTRAINT; v1 takes every constraint from the question text.
- Server-generated IDs: request, query (also the workflow requestId and audit key), job and trace. Clients cannot supply them.
- Tracing: X-Request-Id is always returned. X-Trace-Id and W3C traceparent are accepted and propagated.
- Idempotency-Key is checked against a SHA-256 fingerprint of the normalised request:
  - Same key and same request: the stored job is replayed (Idempotent-Replayed: true).
  - Same key with a different request: 409.
  - Reservation and job registration run under one lock, so concurrent first requests run the workflow once.
- Explain returns plan, stages, prompt, verifier and model versions, evidence IDs, score components, counters, verification status, and `auditAvailable` (true only if the audit write succeeded). It never returns prompt text, raw model output or chain-of-thought.
- Graph neighbours:
  - Depth at most 2 (config max 3).
  - Edge types from a config allowlist.
  - Page size 25 by default, max 100.
  - One 10 s deadline.
  - HMAC-signed opaque cursor.
- AFFILIATED_WITH neighbours and work nodes return 422 GRAPH_QUERY_UNSUPPORTED (no catalogue template yet).

=== 2. Status-code mapping ===
| Status | Error codes |
|---|---|
| 400 | INVALID_JSON, INVALID_REQUEST, INVALID_PARAMETER, INVALID_ID, INVALID_IDEMPOTENCY_KEY, INVALID_CURSOR, EDGE_TYPE_NOT_ALLOWED |
| 401 | UNAUTHORIZED |
| 404 | NOT_FOUND, JOB_NOT_FOUND, QUERY_NOT_FOUND, EVIDENCE_NOT_FOUND, NODE_NOT_FOUND |
| 405 | METHOD_NOT_ALLOWED (with an Allow header) |
| 409 | IDEMPOTENCY_KEY_CONFLICT, REQUEST_ID_REUSED, QUERY_NOT_FINISHED |
| 410 | IDEMPOTENCY_RESULT_EXPIRED |
| 413 | PAYLOAD_TOO_LARGE |
| 415 | UNSUPPORTED_MEDIA_TYPE |
| 422 | UNSUPPORTED_CONSTRAINT, GRAPH_QUERY_UNSUPPORTED |
| 500 | INTERNAL_ERROR, WORKFLOW_FAILED |
| 502 | DOWNSTREAM_FAILURE |
| 503 | CIRCUIT_OPEN, JOB_QUEUE_FULL, CAPACITY_EXHAUSTED, AUDIT_UNAVAILABLE, AUTH_UNAVAILABLE, NOT_READY (all with Retry-After) |
| 504 | WORKFLOW_DEADLINE_EXCEEDED, JOB_TIMEOUT, GRAPH_TIMEOUT |

Error body (schema scholarchain-error.v2, changed in the gate fix round):
- `{"error": {schemaVersion, code, status, message, retryable, requestId, traceId, details}}`.
- `requestId` and `traceId` equal the X-Request-Id and X-Trace-Id headers of the same response. Router.exchange stamps them onto every error body, from every path: routed errors, the API-pool 503 and the overflow 503.
- Stamping applies only when the status is 400 or above and the body has a top-level `error` object. The 200 job view (`scholarchain-job.v1`) of a FAILED or TIMED_OUT job carries an `error` object of {code, status, message} and is never stamped.
- `traceId` is a required parameter everywhere; there is no empty default.
- A valid client X-Trace-Id or W3C traceparent is propagated into both header and body.
- v1 had no traceId. The bump matters for a strict v1 reader that rejects unknown fields.

How workflow outcomes map:
- REQUEST_ID_REUSED -> 409; not charged to the breaker.
- STORE_FAILURE -> 502, DEADLINE_EXCEEDED -> 504, and AUDIT_UNAVAILABLE at write time -> 503. All three are charged to the breaker.
- Every content abstention (identity, evidence, verification, plan, budget) -> 200 with status ABSTAINED.
- No audit store wired -> POST /v1/query is refused with 503 AUDIT_UNAVAILABLE before any workflow, LLM or embedding work. This refusal is not charged to the breaker, and /readyz reports not ready.

When 410 IDEMPOTENCY_RESULT_EXPIRED is returned:
- The Idempotency-Key record is still live (inside the 24 h TTL) and its fingerprint matches, but its job was dropped from the bounded job registry (over 10,000 retained jobs, oldest finished first).
- The workflow is never run a second time for that key; the client must send a new key.

When 503 CAPACITY_EXHAUSTED is returned:
- The API pool and its queue are full.
- The front queue is full (answered by the overflow pool, with Connection: close).
- The graph-call pool and its queue are full.
- The idempotency store holds 10,000 live records and a request brings a new key.

=== 3. Timeout policy ===
All values come from config (`scholarchain.services.*` and `scholarchain.storage.request-path.*`).
- Store call: B = total-budget 15 s per port call, retries included. Storage max-attempts 2; attempt and call timeouts 10 s; connect 3 s.
- Workflow:
  - Built only by `WorkflowSettings.forRequestPath(loaded RequestPathConfig)`.
  - Stage budget 20 s, request deadline 35 s, audit reserve 15 s.
  - Worst case 65,000 ms.
- Request/job timeout: 75 s, measured from submission.
  - Startup is refused unless it exceeds the worst case of the settings actually built. Core checks this at config load, and TimeoutPolicy checks it again at startup.
  - A queued job that times out is marked TIMED_OUT at once, frees its queue slot, and is neutral for the breaker.
  - A running job that times out is interrupted and counts as a breaker failure.
  - A late result never replaces TIMED_OUT.
  - Watchdog timers are cancelled when a job finishes.
  - A job finishes in this order: claim, then report (index evidence, signal the breaker, update metrics), then publish the terminal state, then signal waiters. So a client that sees SUCCEEDED can always fetch that job's evidence, and a result that loses to the timeout fails its claim and indexes nothing.
- Sync window: 5 s. POST waits at most this long, then returns 202 with a job reference.
- Graph call timeout: 10 s for a whole exploration, retries included.
- Circuit breakers (query and graph):
  - 5 consecutive failures open the breaker for 30 s.
  - Half-open admits exactly one trial.
  - Only that trial's own permit can close, re-open or free it.
- JDK server: maxReqTime 30 s, maxRspTime 90 s, idleInterval 30 s.
- Keys:
  - The API key is refreshed every 5 min.
  - The embedding key has a 5 min TTL and is served stale for up to 10 min more while one background refresh runs.
  - Failures are cached for 30 s.
  - Waiters can be interrupted.
- Retry product:
  - Services never retries the workflow, so the create-once audit is never retried by services; it stays at storage's request-path policy.
  - Graph reads use at most 2 service attempts × 2 storage attempts = 4 SDK attempts, on transient errors only, inside the 10 s deadline.

=== 4. Thread pools and queues ===
| Pool | Size and queue | When full |
|---|---|---|
| JDK HttpServer dispatcher | 1 thread | runs no handler |
| front pool (server executor) | 4 threads, queue 1,024 | answers only /healthz, /readyz and /metrics inline; otherwise hands the exchange to the overflow pool |
| overflow pool | 1 to 2 threads, queue 256 | answers 503 CAPACITY_EXHAUSTED with Connection: close; if it is also full, the exchange is dropped and counted (`dropped`) |
| API pool | 32 threads, queue 64 | 503 CAPACITY_EXHAUSTED, answered from the front thread |
| job executor | jobs.max-concurrent 4 threads, queue jobs.queue-capacity 32 | 503 JOB_QUEUE_FULL; the breaker permit is released and no job or idempotency record is registered |
| job watchdog scheduler | 1 thread; one timer per accepted job, cancelled on finish | bounded by the job queue |
| graph-call pool | 8 threads, queue 32 | 503 CAPACITY_EXHAUSTED (permit released) |
| API-key refresher | 1 scheduled thread, every 5 min | one periodic task |
| embedding-key refresher | 1 daemon thread (single-flight) | at most one lookup task |
| rag and storage internal pools | owned by rag and storage | not services' to size |

=== 5. Dependency graph and runtime composition ===
Compile-time edges (all allowed by CLAUDE.md; checkModuleBoundaries passes):
- services -> core:
  - ServicesConfig (including queryAuditTable), ConfigLoader, config sections, IDs, EdgeType
- services -> storage:
  - RequestPathReads.{graphReader, metricCache, entityLinks, vectorStore, objects, queryAudit}
  - SecretsManagerSecretSource.runtime
  - SnapshotCollaboration.load and SnapshotManifest
  - GraphQueries (catalogue templates only; services writes no Cypher)
  - ObjectStore and QueryAuditStore ports
- services -> rag:
  - CollaborationWorkflow, WorkflowSettings, WorkflowStores
  - AnthropicMessagesClient with LlmKeySource and JdkLlmTransport
  - VoyageClient with SecretKeyLookup
  - UntrustedText and EvidenceRenderer (used by DisplayPolicy)
- No reference to hadoop, spark, entity-resolution, storage.loader or storage.fakes from services main code. No AWS client is built in services; every client comes from storage factories.

Runtime composition:
1. ServicesMain.startup runs ConfigLoader.load(sys.env, files), then RuntimeConfig, then ServicesRuntime.build (inside Resources.guarded).
2. build performs, in order:
   - the timeout policy check;
   - request-path ports;
   - the collaboration snapshot (S3, or LocalObjectStore for a local manifest);
   - AuditWiring through RequestPathReads.queryAudit when `query-audit` is set;
   - the LLM and embedder;
   - WorkflowQueryRunner;
   - ServicesApp (services, thin Router, readiness checks);
   - the key refresher;
   - JdkHttpServer (bind);
   - start.
3. Any failure closes everything already built, in reverse order. BindException is included.
4. If the snapshot fails to load, the runner is absent and readiness is false.

=== 6. Authentication ===
- Header: `X-API-Key: <key>` or `Authorization: Bearer <key>`. Exactly one key per request; two are refused.
- The expected key is read from Secrets Manager (`scholarchain.services.api-key-secret-id`) through storage's SecretSource and refreshed every 5 min. Only its SHA-256 digest is held.
- Comparison is constant time (MessageDigest.isEqual on digests). Keys shorter than 16 characters are refused.
- Missing and wrong keys get the same 401 with WWW-Authenticate. The key is never echoed or logged.
- With no resolved key, every authenticated route fails closed with 503 AUTH_UNAVAILABLE.
- /healthz and /readyz are unauthenticated. Every /v1 route and /metrics need the key.
- Content handling:
  - Dataset excerpts are hidden by default. They are shown only when `expose-dataset-excerpts` is true and the request opts in, and then they are fenced and labelled DATASET_EXCERPT_UNVERIFIED. s3:// URIs are scrubbed before fencing, and the fence is re-checked after.
  - Unscreened stored names (Phase 9 F3) are omitted, not escaped, using rag's UntrustedText screens on every response path. Escaping makes a name safe to parse but does not stop it being read as an instruction downstream.
  - Clients get logical source paths, never raw s3:// URIs.

=== 7. Documented limits ===
- Single instance. These are in memory and not shared between replicas:
  - jobs (at most 10,000);
  - idempotency records (24 h, at most 10,000, never evicted while live);
  - the evidence index (24 h, at most 50,000);
  - cursors (HMAC-SHA256 with a random per-process key; invalid after a restart or on another replica).
  Behind several replicas there is no cross-replica idempotency, and a job, evidence or cursor ID may be unknown to the replica that receives the request.
- Explain and evidence are served only for queries this instance answered.
- No rate limiting; only the bounded pools in section 4.
- No CORS headers, so browsers refuse cross-origin calls.
- /healthz and /readyz are unauthenticated. They return only fixed text, booleans and counts: no configuration, secret IDs, table names or paths.

=== 8. Review history ===
Full detail is in review-and-fixes.md.
- Round 1: REQUEST CHANGES (2 major, 10 minor). Human-authorized fix round 1 followed.
- Round 2: REQUEST CHANGES (1 major, 10 minor). Human-authorized fix round 2 followed, including storage's audit factory.
- Round 3 (final authorized round): APPROVE, 0 blocker, 0 major, 1 minor open.
- APPROVE scope:
  - The reviewer read code only (Read, Grep, Glob). It had no shell and no git diff; the GitHub MCP server did not connect.
  - The test evidence comes from the sbt run on the final tree: it exited 0 with 2,361 tests and 0 failed, and the reviewer read that log.
  - The reviewer did not re-read KvQueryAuditStore itself. Its create-once semantics are taken from storage's docs and QueryAuditFactorySuite.
  - "Fails without the fix" was argued from each test's construction, not shown by reverting the fixes (except one core FieldReader test, which domain-engineer ran with the fix reverted).

- Gate fix round (after the APPROVE): the gate check found criteria 2 (trace IDs on errors) and 4 (examples matching contract tests) PARTIAL. The human authorized one small service-engineer round. The changes are in sections 2 and 11; the run gave 2,380 tests, exit 0.
- Gate-round review: the human asked code-reviewer to review only the gate-round change, read-only. Verdict REQUEST CHANGES: 0 blocker, 2 major, 3 minor, 5 nits.
  - MAJOR-1: 200 job-status bodies were stamped.
  - MAJOR-2: evidence was indexed after the job became visible as SUCCEEDED (a production ordering bug that also made the examples flaky).
  - MINOR-1: sleep-ordered real-server test.
  - MINOR-2: the secrets scan covered only the committed files.
  - MINOR-3: untyped ID placeholders and a loose timestamp check.
  - Confirmed sound: no secrets in the examples, a strict matcher apart from `<text>`, trace IDs on every error path, and validated client trace input.
- Gate-round review fix round: the human authorized one round with no second review. All findings and nits were fixed, and the date was removed from the ApiError comment. `sbt check` exit 0, 2,386 tests. These fixes have not been code-reviewed; their evidence is the sbt run. Details are in review-and-fixes.md.

=== 9. Open finding (minor, not fixed; no rounds remain) ===
- Owner: service-engineer.
- Files: modules/services/src/main/scala/scholarchain/services/runtime/LocalObjectStore.scala (lines 40 and 52-58; head at 45-50) and the same pattern in SnapshotLoader.fromLocal (ServicesRuntime.scala lines 149-151).
- Check-then-read race: `fileOf` checks that `toRealPath()` stays under the real root, but returns the unresolved path, and the read follows symlinks again. A file swapped for a symlink between the check and the read is followed.
- Unbounded read: `readAllBytes` ignores the earlier size check, so a link to an endless device can exhaust memory (OutOfMemoryError is fatal and escapes the catch).
- Impact: LOCAL runs only. The attacker needs write access to the run directory, and storage's SHA-256 manifest check rejects foreign content unless the manifest is also controlled.
- Fix direction: read through the resolved real path or with NOFOLLOW_LINKS, and through a bounded stream (at most maxBytes+1).

=== 10. Phase 12 needs (infra-engineer; all security-relevant, human approval before apply) ===
- QueryAudit DynamoDB table (audit v3 item schema from Phase 9), with IAM for PutItem and GetItem on it for the runtime role.
- The service API-key secret in Secrets Manager, plus GetSecretValue for the runtime role on the API-key, LLM-key and embedding-key secrets.
- Read access to the collaboration snapshot prefix.
- Service task settings:
  - SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT
  - SCHOLARCHAIN_SERVICES_API_KEY_SECRET_ID
  - SCHOLARCHAIN_SERVICES_SNAPSHOT_MANIFEST_URI
  - SCHOLARCHAIN_SERVICES_HTTP_HOST=0.0.0.0 inside a container (default is 127.0.0.1)
  - other SCHOLARCHAIN_SERVICES_* overrides as needed
- Service exposure (ingress/TLS; no custom domain assumed).
- The runtime role must not allow elasticmapreduce:AddJobFlowSteps or elasticmapreduce:RunJobFlow.
- Until the table exists and the key is set, /readyz reports not ready and POST /v1/query returns 503 AUDIT_UNAVAILABLE by design.

=== 11. Request and response examples (gate criterion 4) ===
- Location: modules/services/src/test/resources/examples/. One file per exchange:
  - query-request, sync-answer, async-job;
  - job-status, job-result;
  - evidence;
  - graph-node, graph-neighbors (with cursor);
  - explain;
  - error (404 EVIDENCE_NOT_FOUND with a client trace ID);
  - healthz, readyz.
- Layout: `{"name", "request": {method, path, query?, headers?, body?}, "response": {status, body?}}`.
  - Path variables such as {jobId}, {queryId}, {metricEvidenceId}, {adaId} and {cursor} are filled from earlier scenario steps.
  - `<api-key>` stands for the fixture key.
- Placeholders in response bodies (typed after the gate-round review):
  - `<request-id>`, `<query-id>`, `<job-id>`, `<trace-id>`, each checked against its own prefix and shape;
  - `<kind-id>` for content-addressed IDs, for example `<res-id>`, `<evd-id>`, `<bnd-id>`, `<run-id>`, `<edge-id>`, `<clm-id>`;
  - `<sha256>`;
  - `<timestamp>`, parsed as a real instant with java.time.Instant;
  - `<cursor>`;
  - `<text>`: free prose (`answer`, `text`, `statement`);
  - `<number>`: latency and token counters.
- Checked by modules/services/src/test/scala/scholarchain/services/ExamplesContractSuite.scala (17 tests).
  - IDs must agree across fields: jobId against its job and result links, queryId against the explain link and the explain body, the sync `result.requestId` against queryId, and the evidence `queryIds` against the scenario's queries.
  - "review MINOR-2: the real, un-normalised responses and headers hold no secrets or prompts" scans every raw body and header for the fixture API key, the secret ID, AKIA/ASIA key shapes, `arn:`, `s3://`, host names, the `UNTRUSTED_` fence word and system-prompt text.
  - The scenario waits on each job's own completion signal, not on polling.
  - The README explains the two non-example scenario requests: the cursor prefetch, and the blocker job that keeps async-job deterministically QUEUED.
  - Each example request is sent through ServicesApp.handle with the fixture fakes, and the real body is normalised the same way.
  - The test then requires equal status, equal key sets at every level (no missing or extra fields), equal JSON types, and literal equality of stable values.
  - "the matcher fails on a renamed, removed or extra field and on a changed type" proves the matcher is strict.
  - "examples hold no secrets, real IDs, account IDs or ARNs" scans the files.
- The examples were generated once from real responses over the fixture world, then reviewed by service-engineer. They are now golden contracts: changing a message or an enum value means updating the example.
- Documented in modules/services/README.md.
