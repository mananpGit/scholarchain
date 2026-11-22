Use the service-engineer agent to implement ScholarChain RESTful microservices in Scala 3.
  
  Required services:
    
  1. Query API 
  - POST /v1/query
  - Validate request.
  - Create query ID and idempotency record.
  - Start synchronous or asynchronous Graph-RAG workflow.
  - Return answer or job reference.
  
  2. Jobs API
  - GET /v1/jobs/{jobId} 
  - GET /v1/jobs/{jobId}/result
  - Report state, timestamps, stage, errors, and result link.
  
  3. Evidence API
  - GET /v1/evidence/{evidenceId}
  - Return provenance, source record, source URI, graph path or text pointer, and compact supporting content.
  
  4. Graph exploration API
  - GET /v1/graph/nodes/{nodeId}
  - GET /v1/graph/nodes/{nodeId}/neighbors
  - Bound depth, edge types, result count, and timeout.
  
  5. Explain and audit API 
  - GET /v1/explain/{queryId}
  - Return QueryPlan, stages executed, prompt versions, model versions, evidence IDs, score components, counters, and verification status.
  - Do not return hidden chain-of-thought. 
  
  6. Operations endpoints
  - GET /healthz
  - GET /readyz
  - GET /metrics when the deployment model permits it

  Required HTTP behavior:
  - JSON request and response contracts.
  - Path-based API versioning.
  - Request IDs and trace IDs.
  - Idempotency-Key support for POST operations.
  - Pagination or cursoring for graph neighborhoods.
  - Timeouts, bounded retries, and circuit breakers.
  - Typed error model.
  - Authentication and authorization appropriate to the course deployment.
  - No secrets or raw credentials in responses or logs.
  - Thin routes; application logic belongs in services and ports.

  Required tests:
  - Successful synchronous query.
  - Asynchronous query path.
  - Invalid JSON.
  - Unsupported query constraint.
  - Missing evidence.
  - Idempotent repeated request.
  - Timeout and downstream failure.
  - Unauthorized request.
  - Health and readiness distinction.
  - Full query-to-evidence lifecycle with fakes.

  Run sbt check.
  Report route table, status-code mapping, timeout policy, dependency graph, authentication method, and exact test counts.

  Context (read first):
  - Read docs/agent-runs/phase-09/final-report.md and review-and-fixes.md before designing. Phase 9 is committed.
  - Entry point: CollaborationWorkflow.run(WorkflowRequest(requestId, question)). Response schema is
    collab-workflow-response.v2. Audit v3 (QueryAudit table, create-once). Verifier v9, claim templates v2.
  - The service generates requestId/queryId server-side. REQUEST_ID_REUSED maps to a clear typed error. The
    client's Idempotency-Key is separate: the same key and body returns the stored result; the same key with a
    different body returns a conflict.
  - Wire RequestPathReads, CollaborationStoragePorts, the collaboration snapshot, SecretSource and
    AnthropicMessagesClient. The snapshot manifest needs a config key, owned by domain-engineer.
  - ALWAYS build the workflow settings from the loaded RequestPathConfig (WorkflowSettings.forRequestPath).
  - Timeouts come from config. The workflow worst case is 65,000 ms (35 s request timeout = 20 s stage budget +
    15 s audit reserve; 15 s per store call). The REST timeout must sit above 65 s; anything beyond a short sync
    window uses the async job path.
  - Dataset excerpts are untrusted. Hide them from API responses by default; expose them only behind an
    explicit opt-in flag, fenced and marked unverified.
  - Stored names in the resolutions JSON are unscreened (F3). Decide how the API displays them (escape or omit).
  - Explain API returns audit fields only (plan, stages, prompt/verifier/model versions, evidence IDs, counters,
    verification status). Never prompt text, raw model output or chain-of-thought.
  - Auth: simple API key, the value read from Secrets Manager via SecretSource; the key is never logged or returned.
  - No live AWS, Terraform or network calls. Label all results LOCAL/FIXTURE. No custom domain is assumed.

  Do not commit. At the end, give me the sbt check command, exit code and exact test counts per module, and the
  route table, status-code mapping, timeout policy, dependency graph and auth method. If a code review is part
  of the workflow, run phase-wide review rounds as in Phase 9, but stop after the first round that returns
  REQUEST CHANGES and list the findings instead of looping.