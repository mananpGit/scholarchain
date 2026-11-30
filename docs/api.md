# ScholarChain REST API route reference

Owner: documentation-engineer. Built from `modules/services` at commit `1782097130f48f2e62c8cb276963dd446c3c1564`. Every row gives the source `file:line`. Paths are relative to `modules/services/src/main/scala/scholarchain/services/`.

This reference was written by reading the code. No request was sent to a running service while writing it. Live behaviour behind API Gateway is "not replayed: needs the live stack" (the stack was torn down after Phase 15; [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Overview").

The checked request and response examples are in `modules/services/src/test/resources/examples/` (one file per route), described in [modules/services/README.md](../modules/services/README.md). `ExamplesContractSuite` compares each example with a real response from the fixture fakes during `sbt check`. Per this work order `sbt check` was not run for this document; test-engineer runs it.

Related: [docs/architecture.md](architecture.md), [docs/data-lineage.md](data-lineage.md), [docs/service-limits.md](service-limits.md), [docs/threat-model.md](threat-model.md), [docs/runbook.md](runbook.md), [README.md](../README.md), [docs/deliverables.md](deliverables.md).

## 1. Conventions

| Topic | Rule | Source |
| --- | --- | --- |
| Path version | `/v1` prefix for application routes | `api/ServicesApp.scala:39` |
| Authentication | Every `/v1` route and `/metrics` need the API key, sent either as `X-API-Key: <key>` or as `Authorization: Bearer <key>`. Exactly one key may be presented. Missing, malformed, and wrong keys all get the same 401 `UNAUTHORIZED` with a `WWW-Authenticate` challenge. When no expected key is resolved, the answer is 503 `AUTH_UNAVAILABLE` (fail closed). The expected key comes from Secrets Manager and is held only as a SHA-256 digest, compared in constant time. The minimum key length is 16. | `app/Auth.scala:12-28`, `:60-65`, `:106-140`; `http/Router.scala:157-164` |
| Request and trace IDs | The server always generates `X-Request-Id` and ignores any client value. The trace ID comes from a valid `X-Trace-Id` (`^[A-Za-z0-9._:-]{8,128}$`), else from a valid W3C `traceparent`, else it is generated. A valid `traceparent` is echoed back. | `http/Router.scala:43-45`, `:70-71`, `:88-96` |
| Response headers on every response | `X-Request-Id`, `X-Trace-Id`, `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`. No CORS headers. | `http/Router.scala:55-57`, `:114-118` |
| Error body | `{"error": {"schemaVersion": "scholarchain-error.v2", "code", "status", "message", "retryable", "requestId", "traceId", "details"}}`. `requestId` and `traceId` equal the headers. Messages are fixed text. `Retry-After` is set when the error carries `retryAfterSeconds`. | `api/ApiError.scala:64-96`; `http/Router.scala:98-112`; `http/Http.scala:104` |
| No raw S3 URIs | Every JSON body is passed through `SourcePaths.scrub` before it is sent | `http/Router.scala:113`; `app/SourcePaths.scala:40` |
| Routing errors | Unknown path: 404 `NOT_FOUND`. Known path with another method: 405 `METHOD_NOT_ALLOWED` with `Allow`. A path longer than 2048 characters matches no route. | `http/Router.scala:72`, `:137-155` |
| Body size | A body larger than `services.http.max-request-body-bytes` (default 16384) gets 413 `PAYLOAD_TOO_LARGE`. The transport stops reading at the bound and closes the connection. | `http/Router.scala:165-174`; `http/JdkHttpServer.scala:37-40`; [reference.conf:163](../modules/core/src/main/resources/reference.conf) |
| Query string | Malformed percent-encoding gets 400: `INVALID_CURSOR` when only `cursor` is malformed, otherwise `INVALID_QUERY`. Values are never echoed. Each route refuses unknown parameters with 400 `INVALID_PARAMETER`. | `http/Router.scala:51-53`, `:189-203`; `api/ServicesApp.scala:147-161` |
| Handler exception | 500 `INTERNAL_ERROR`, fixed text | `http/Router.scala:177-186` |
| Overload | A full API pool gets 503 `CAPACITY_EXHAUSTED` with `Retry-After: 1`. Health, readiness, and metrics are answered on the front pool, so they stay prompt. | `http/JdkHttpServer.scala:24-35`, `:155-176` |

ID shapes: `jobId` `^job_[0-9a-f]{32}$`, `queryId` `^qry_[0-9a-f]{32}$`, `requestId` `^req_[0-9a-f]{32}$` (`app/Ids.scala:23-25`); `evidenceId` `evd:<32 hex>` (`app/EvidenceService.scala:58`); `nodeId` `res:<32 hex>` (`app/GraphService.scala:141`).

## 2. Route table

The route list is at `api/ServicesApp.scala:267-281` and the route comment at `api/ServicesApp.scala:39-51`.

| Method | Path | Auth | Handler | Success | Response schema |
| --- | --- | --- | --- | --- | --- |
| GET | `/healthz` | no | `api/ServicesApp.scala:268` | 200 | `scholarchain-health.v1` (`app/Health.scala:57-59`) |
| GET | `/readyz` | no | `api/ServicesApp.scala:263-265`, `:269` | 200 ready or degraded, 503 not ready | `scholarchain-health.v1` (`app/Health.scala:61-75`) |
| GET | `/metrics` | yes | `api/ServicesApp.scala:277-281` (only when `services.metrics-enabled`, default true) | 200 text | Prometheus text (`app/Metrics.scala`) |
| POST | `/v1/query` | yes | `api/ServicesApp.scala:163-201`, `:270` | 200 answer or 202 job | `scholarchain-query-response.v1` or `scholarchain-job.v1` (`app/QueryService.scala:359-361`) |
| GET | `/v1/jobs/{jobId}` | yes | `api/ServicesApp.scala:217-220`, `:271` | 200 | `scholarchain-job.v1` (`app/QueryService.scala:372-396`) |
| GET | `/v1/jobs/{jobId}/result` | yes | `api/ServicesApp.scala:222-238`, `:272` | 200 answer, 202 still running, or the job's typed error | `scholarchain-query-response.v1` (`app/QueryService.scala:403-448`) |
| GET | `/v1/evidence/{evidenceId}` | yes | `api/ServicesApp.scala:240-246`, `:273` | 200 | `scholarchain-evidence.v1` (`app/EvidenceService.scala:45-149`) |
| GET | `/v1/graph/nodes/{nodeId}` | yes | `api/ServicesApp.scala:248-251`, `:274` | 200 | `scholarchain-graph-node.v1` (`app/GraphService.scala:124`, `:218`) |
| GET | `/v1/graph/nodes/{nodeId}/neighbors` | yes | `api/ServicesApp.scala:253-256`, `:275` | 200 | `scholarchain-graph-neighbors.v1` (`app/GraphService.scala:125`, `:281-388`) |
| GET | `/v1/explain/{queryId}` | yes | `api/ServicesApp.scala:258-261`, `:276` | 200 | `scholarchain-explain.v1` (`app/ExplainService.scala:6-64`) |

## 3. Routes in detail

### 3.1 GET /healthz and GET /readyz

- **Liveness** returns `{"schemaVersion": "scholarchain-health.v1", "status": "ok"}` and reads no dependency (`app/Health.scala:43-44`, `:59`).
- **Readiness** runs every check. It returns 200 with `status` `ready`, or `degraded` when only advisory checks fail, and 503 with `not-ready` when a critical check fails. The body lists `checks` (`name`, `ok`, `detail`) and `degraded` (`app/Health.scala:45-50`, `:61-75`).
- **Built-in checks:** `api-key`, `workflow`, the audit wiring, runtime checks such as `collaboration-snapshot`, and the advisory `circuit-breaker:query` and `circuit-breaker:graph` (`api/ServicesApp.scala:109-121`; `runtime/ServicesRuntime.scala:236-242`).
- **Content:** details are fixed text or counts. They never include a bucket, table, endpoint, secret ID, or exception message (`app/Health.scala:3-5`, `:52-54`).

### 3.2 POST /v1/query

Request (`scholarchain-query-request.v1`, `app/QueryService.scala:31-56`):

| Field | Type | Rule | Source |
| --- | --- | --- | --- |
| `question` | string | required, not blank, at most `maxQuestionChars` (`TokenBudget.maxQuestionChars` default 1000) | `app/QueryService.scala:122-131`; [Llm.scala:149](../modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala) |
| `mode` | string | `auto` (default: waits up to the sync window) or `async` (returns 202 at once) | `app/QueryService.scala:24-29`, `:132-140` |
| `includeDatasetExcerpts` | boolean | default false; excerpts are shown only if the server also enables `services.expose-dataset-excerpts` (default false) | `app/QueryService.scala:141-144`, `:427`; [reference.conf:202](../modules/core/src/main/resources/reference.conf) |
| `constraints` | object | must be empty or absent; any key gets 422 `UNSUPPORTED_CONSTRAINT` | `app/QueryService.scala:145-162` |

Validation order: `Content-Type` must be `application/json` (415). No query parameters are accepted. The workflow must be wired (503 `NOT_READY`, `Retry-After: 30`). An audit store must be wired (503 `AUDIT_UNAVAILABLE`). Then the body is parsed: strict UTF-8, not empty, nesting depth at most 16, valid JSON, a JSON object, no unknown fields (`api/ServicesApp.scala:163-186`; `app/QueryService.scala:58-108`, `:110-178`).

Optional header `Idempotency-Key` (`^[A-Za-z0-9_-]{8,128}$`). The same key with the same normalised body replays the job and adds `Idempotent-Replayed: true`. The same key with a different body gets 409 `IDEMPOTENCY_KEY_CONFLICT`. A live key whose job is no longer held gets 410 `IDEMPOTENCY_RESULT_EXPIRED`. A full idempotency store gets 503 `CAPACITY_EXHAUSTED` (`app/QueryService.scala:236-297`; `app/Idempotency.scala:52`).

Admission: an open query breaker gives 503 `CIRCUIT_OPEN`. A full job queue gives 503 `JOB_QUEUE_FULL` with `maxConcurrent` and `queueCapacity` in `details` (`app/QueryService.scala:301-337`).

Responses:

- **202** returns the job view (`scholarchain-job.v1`) with `Location: /v1/jobs/{jobId}` (`app/QueryService.scala:398-400`).
- **200** returns `schemaVersion`, `queryId`, `jobId`, `state`, `evidenceBundleId`, `evidenceIds`, `result` (the workflow response after the display policy), `display`, and `links` (`app/QueryService.scala:426-447`).
- **Workflow abstentions** such as an ambiguous researcher or insufficient evidence are answers (200).
- **Infrastructure abstentions** become errors: `REQUEST_ID_REUSED` 409, `AUDIT_UNAVAILABLE` 503, `STORE_FAILURE` gives 502 `DOWNSTREAM_FAILURE`, and `DEADLINE_EXCEEDED` gives 504 `WORKFLOW_DEADLINE_EXCEEDED` (`app/Jobs.scala:36-80`). A job that runs past `services.query.request-timeout` gives 504 `JOB_TIMEOUT` (`app/JobRuntime.scala:135`).

### 3.3 GET /v1/jobs/{jobId} and GET /v1/jobs/{jobId}/result

- **Job view.** `jobId`, `queryId`, `state` (`QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `TIMED_OUT`), `stage`, `stagesExecuted`, `createdAt`, `startedAt`, `finishedAt`, `error`, and `links` (`app/QueryService.scala:372-396`; `app/Jobs.scala:19-24`).
- **`/result`.** Accepts only `includeDatasetExcerpts` (`true` or `false`, else 400 `INVALID_PARAMETER`). It returns 200 with the answer, 202 while the job is not done, or the job's typed error with `jobId` and `queryId` added to `details` (`api/ServicesApp.scala:222-238`; `app/QueryService.scala:403-425`).
- **Errors.** A malformed ID gets 400 `INVALID_ID`. An unknown or expired job gets 404 `JOB_NOT_FOUND` (`api/ServicesApp.scala:203-215`).
- **Scope.** Jobs live in process memory. The registry holds at most 10000 jobs for the idempotency TTL (`api/ServicesApp.scala:28-35`, `:75`).

### 3.4 GET /v1/evidence/{evidenceId}

- **Query parameter:** `includeDatasetExcerpts`.
- **Response fields:** `evidenceId`, `kind`, `class`, `subjects`, `window`, `provenance` (`sourceRunId`, `metricVersion`, `sourceRecordIds`, `bundleIds`, `queryIds`), `sourceRecord`, `sourcePath` (logical and bucket-free), `graphPath` (path kinds), `textPointer` (semantic context), `content` (`statement`, at most 40 `facts`, `score`, `excerpt` fields), and `display` (`app/EvidenceService.scala:45-149`).
- **Errors:** 400 `INVALID_ID`, 404 `EVIDENCE_NOT_FOUND`.
- **Scope:** only evidence from queries this instance answered within the retention period, at most 50000 items (`app/EvidenceService.scala:7-14`; `api/ServicesApp.scala:32`).

### 3.5 GET /v1/graph/nodes/{nodeId}

- **Input:** no query parameters. `nodeId` must be a researcher ID. A work ID gets 422 `GRAPH_QUERY_UNSUPPORTED`. Any other shape gets 400 `INVALID_ID`. A node that does not exist gets 404 `NODE_NOT_FOUND` (`app/GraphService.scala:133-141`, `:218-223`).
- **Display names:** screened by `UntrustedText.showablePersonName` (`app/GraphService.scala:229-234`).
- **Store errors:** 502 `DOWNSTREAM_FAILURE`, 503 `CIRCUIT_OPEN` or `CAPACITY_EXHAUSTED`, 504 `GRAPH_TIMEOUT` (`app/GraphService.scala:154-213`).

### 3.6 GET /v1/graph/nodes/{nodeId}/neighbors

Query parameters. Each may be given once, and an unknown parameter gets 400 (`app/GraphService.scala:281-294`).

| Parameter | Default | Rule | Source |
| --- | --- | --- | --- |
| `edgeType` | first traversable configured type | It must be in `services.graph.edge-types`, else 400 `EDGE_TYPE_NOT_ALLOWED`. Only `COAUTHORED_WITH` and `AUTHORED` have templates. An allowed type without a template gets 422 `GRAPH_QUERY_UNSUPPORTED`. | `app/GraphService.scala:298-319`, `:452` |
| `depth` | 1 | `1..services.graph.max-depth` (default 2). `AUTHORED` allows depth 1 only. | `app/GraphService.scala:321-328`; [reference.conf:179](../modules/core/src/main/resources/reference.conf) |
| `limit` | `default-page-size` (25) | `1..max-page-size` (100) | `app/GraphService.scala:329`; [reference.conf:180-181](../modules/core/src/main/resources/reference.conf) |
| `window` | `1000-2027` | `YYYY-YYYY`, `COAUTHORED_WITH` only | `app/GraphService.scala:330-341`; [Plan.scala:157](../modules/rag/src/main/scala/scholarchain/rag/workflow/Plan.scala) |
| `cursor` | none | An opaque HMAC-SHA256-signed cursor, at most 512 characters. It is valid only on the issuing instance until restart, and only for the same node, edge type, depth, and window. Otherwise 400 `INVALID_CURSOR`. | `app/GraphService.scala:27-89`, `:343-356` |

- **Response fields:** `nodeId`, `edgeType`, `depth`, `window`, `limit`, `items`, `count`, `nextCursor`, `exhaustive`, `bounds` (`maxDepth`, `maxPageSize`, `maxItems`, `maxTemplateCalls`, `templateCalls`, `callTimeoutMillis`), and `display` (`app/GraphService.scala:364-388`).
- **Bounds:** at most `GraphQueries.MaxLimit` (500) items per exploration and 25 template calls (`app/GraphService.scala:455-458`; [GraphReader.scala:51](../modules/storage/src/main/scala/scholarchain/storage/ports/GraphReader.scala)).
- **Query text:** the service writes no query text. It uses storage's fixed parameterised catalogue (`app/GraphService.scala:91-92`; [GraphQueries.scala](../modules/storage/src/main/scala/scholarchain/storage/neptune/GraphQueries.scala)).

### 3.7 GET /v1/explain/{queryId}

- **Response fields:** audit fields only. `queryId`, `jobId`, `jobState`, `errorCode`, `auditAvailable`, `workflowResponseAvailable`, and `workflow`. `workflow` holds `outcome`, `abstentionReason`, the hashed `plan`, `stagesExecuted` with latencies, `versions` (model ID, prompt labels and SHA-256, schema versions), `evidence` (bundle ID, evidence IDs, metric versions, graph run IDs), `scoreComponents`, `counters`, `verification`, and `audit` (`questionSha256`, `answerSha256`, resolved IDs) (`app/ExplainService.scala:6-17`, `:51-133`).
- **Never included:** prompt text, question or answer text, raw model output, or names (`app/ExplainService.scala:14-16`).
- **Errors:** 400 `INVALID_ID`, 404 `QUERY_NOT_FOUND`, and 409 `QUERY_NOT_FINISHED` with `Retry-After: 1` (`app/ExplainService.scala:21-43`).

## 4. Error codes

From `api/ApiError.scala:8-59`. Each code has exactly one status.

| Code | HTTP | Retryable | Line |
| --- | --- | --- | --- |
| `INVALID_JSON` | 400 | no | 10 |
| `INVALID_REQUEST` | 400 | no | 11 |
| `INVALID_PARAMETER` | 400 | no | 12 |
| `INVALID_ID` | 400 | no | 13 |
| `INVALID_IDEMPOTENCY_KEY` | 400 | no | 14 |
| `INVALID_CURSOR` | 400 | no | 15 |
| `EDGE_TYPE_NOT_ALLOWED` | 400 | no | 16 |
| `INVALID_QUERY` | 400 | no | 19 |
| `UNAUTHORIZED` | 401 | no | 22 |
| `NOT_FOUND` | 404 | no | 25 |
| `JOB_NOT_FOUND` | 404 | no | 26 |
| `QUERY_NOT_FOUND` | 404 | no | 27 |
| `EVIDENCE_NOT_FOUND` | 404 | no | 28 |
| `NODE_NOT_FOUND` | 404 | no | 29 |
| `METHOD_NOT_ALLOWED` | 405 | no | 30 |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | no | 33 |
| `REQUEST_ID_REUSED` | 409 | yes | 34 |
| `QUERY_NOT_FINISHED` | 409 | yes | 35 |
| `IDEMPOTENCY_RESULT_EXPIRED` | 410 | no | 38 |
| `PAYLOAD_TOO_LARGE` | 413 | no | 41 |
| `UNSUPPORTED_MEDIA_TYPE` | 415 | no | 42 |
| `UNSUPPORTED_CONSTRAINT` | 422 | no | 43 |
| `GRAPH_QUERY_UNSUPPORTED` | 422 | no | 44 |
| `INTERNAL_ERROR` | 500 | no | 47 |
| `WORKFLOW_FAILED` | 500 | no | 48 |
| `DOWNSTREAM_FAILURE` | 502 | yes | 49 |
| `CIRCUIT_OPEN` | 503 | yes | 50 |
| `JOB_QUEUE_FULL` | 503 | yes | 51 |
| `CAPACITY_EXHAUSTED` | 503 | yes | 53 |
| `AUDIT_UNAVAILABLE` | 503 | yes | 54 |
| `AUTH_UNAVAILABLE` | 503 | yes | 55 |
| `NOT_READY` | 503 | yes | 56 |
| `WORKFLOW_DEADLINE_EXCEEDED` | 504 | yes | 57 |
| `JOB_TIMEOUT` | 504 | yes | 58 |
| `GRAPH_TIMEOUT` | 504 | yes | 59 |

## 5. Query examples

The host and key are placeholders. These commands were not run for this document: not replayed, needs the live stack. The local service listens on `127.0.0.1:8080` by default ([reference.conf:161-162](../modules/core/src/main/resources/reference.conf)).

```sh
# Liveness and readiness (no key)
curl -sS https://<api-host>/healthz
curl -sS https://<api-host>/readyz

# Ask a question; wait up to the sync window, else get 202 and a job link
curl -sS -X POST https://<api-host>/v1/query \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <api-key>' \
  -H 'Idempotency-Key: <8-128 chars of A-Za-z0-9_->' \
  -d '{"question": "<question naming a researcher>", "mode": "auto"}'

# Poll the job and fetch its result
curl -sS -H 'X-API-Key: <api-key>' https://<api-host>/v1/jobs/<job-id>
curl -sS -H 'X-API-Key: <api-key>' https://<api-host>/v1/jobs/<job-id>/result

# Inspect one cited evidence item and the audit view of the query
curl -sS -H 'X-API-Key: <api-key>' https://<api-host>/v1/evidence/<evidence-id>
curl -sS -H 'X-API-Key: <api-key>' https://<api-host>/v1/explain/<query-id>

# Explore the graph: one researcher node and a page of coauthors in a window
curl -sS -H 'X-API-Key: <api-key>' https://<api-host>/v1/graph/nodes/<res-id>
curl -sS -H 'X-API-Key: <api-key>' \
  'https://<api-host>/v1/graph/nodes/<res-id>/neighbors?edgeType=COAUTHORED_WITH&depth=1&limit=25&window=2016-2020'
```

## 6. Deployed edge

In the Terraform runtime stack the service sits behind an API Gateway HTTP API with stage and route throttles. That stack is described in [docs/service-limits.md](service-limits.md) and [docs/threat-model.md](threat-model.md). There is no explicit `POST /v1/query` route. Queries and every path variant of them go through `$default` at the query limits. The explicit routes are the read-only GET routes listed in `general_limit_routes` ([infra/terraform/runtime/ingress.tf:88-148](../infra/terraform/runtime/ingress.tf)). The HTTP API integration timeout is at most 30 s ([ingress.tf:16-17](../infra/terraform/runtime/ingress.tf), `timeout_milliseconds = 30000` at line 86). The service's 5 s sync window ([reference.conf:175](../modules/core/src/main/resources/reference.conf)) keeps a synchronous answer inside it.
