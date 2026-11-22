# modules/services: request and response examples

Owner: service-engineer.

`src/test/resources/examples/` holds one request/response example per API shape:

| File | Request |
| --- | --- |
| `healthz.json` | `GET /healthz` (liveness, no key) |
| `readyz.json` | `GET /readyz` (readiness, no key) |
| `query-request.json` | `POST /v1/query` with every request field (status only) |
| `sync-answer.json` | `POST /v1/query`, answered within the sync window (200) |
| `async-job.json` | `POST /v1/query` with `"mode": "async"` (202 job reference) |
| `job-status.json` | `GET /v1/jobs/{jobId}` |
| `job-result.json` | `GET /v1/jobs/{jobId}/result` |
| `evidence.json` | `GET /v1/evidence/{evidenceId}` |
| `graph-node.json` | `GET /v1/graph/nodes/{nodeId}` |
| `graph-neighbors.json` | `GET /v1/graph/nodes/{nodeId}/neighbors?limit=2&cursor=...` |
| `explain.json` | `GET /v1/explain/{queryId}` |
| `error.json` | a typed error (`scholarchain-error.v2`, 404) with a client `X-Trace-Id` |

## Layout

```json
{"name": "<file name>",
 "request":  {"method": "GET", "path": "/v1/jobs/{jobId}", "query": "a=1",
              "headers": {"X-API-Key": "<api-key>"}, "body": {}},
 "response": {"status": 200, "body": {}}}
```

- `query`, `headers` and `body` are optional.
- `{jobId}`, `{queryId}`, `{metricEvidenceId}`, `{adaId}` and `{cursor}` are filled from earlier
  steps of the scenario.
- `<api-key>` stands for the test API key.
- A response without `body` is checked on status only.

The scenario also sends two requests that have no example file:

- The cursor prefetch, `GET /v1/graph/nodes/{adaId}/neighbors?limit=2`, supplies `{cursor}` for
  `graph-neighbors.json` (its second page). It runs no query.
- The blocker job, an async question about Ben Spectral sent just before `async-job`, holds the
  only job worker. As a result `async-job.json` is always `QUEUED`, with stage `queued` and
  `startedAt` null.
- Neither adds to `evidence.json`. That file is Ada's metric evidence, read by the three Ada
  queries (`query-request`, `sync-answer`, `async-job`), so its `provenance.queryIds` holds three
  `<query-id>` entries and one `<bnd-id>`.

## Placeholders in response bodies

| Placeholder | Stands for |
| --- | --- |
| `<request-id>`, `<query-id>`, `<job-id>`, `<trace-id>` | a server-generated `req_`, `qry_`, `job_` or `trc_` ID (prefix plus 32 hex), also inside a link |
| `<res-id>`, `<evd-id>`, `<bnd-id>`, `<run-id>`, `<edge-id>`, `<clm-id>`, ... | a content-addressed ID of that kind (`<kind>:` plus 32 hex) |
| `<sha256>` | a `sha256:` digest |
| `<timestamp>` | a string that `java.time.Instant.parse` accepts |
| `<cursor>` | a graph cursor |
| `<text>` | generated prose (`answer`, `text`, `statement`) |
| `<number>` | a timing or token counter (`latencyMillis`, `inputTokens`, `outputTokens`) |

Every other value is literal. The data is the synthetic fixture world of the tests (LOCAL/FIXTURE).
No example holds a secret, a real ID, an account ID, an ARN or an `s3://` URI.

## Check

`ExamplesContractSuite` (`src/test/scala/scholarchain/services/ExamplesContractSuite.scala`):

1. It replays every request through `ServicesApp.handle` with the fixture fakes.
2. It normalises the real response with the same placeholders.
3. It requires the result to equal the example.

So a renamed, removed or extra field, a changed JSON type or a changed stable value fails the build (`sbt check`).

The suite also checks two more things:

- ID agreement across fields and links: jobId and its job and result links, queryId and the
  explain link and explain body.
- The raw, un-normalised responses and headers hold no API key, secret ID, AWS access key, ARN,
  `s3://` URI, host name, fence word or prompt text.
