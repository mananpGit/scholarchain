STATUS: COMPLETE (offline, LOCAL/FIXTURE); live evidence BLOCKED-ON the AWS window
  - Every Phase 9 work-order deliverable is built and evidenced offline:
    - the ten-stage workflow;
    - versioned prompts and schemas;
    - the allowlisted plan;
    - identity resolution with abstention;
    - bounded graph templates;
    - typed claims with a deterministic verifier and fixed claim templates;
    - the audit (hashes only, create-once);
    - the offline benchmark (collab-benchmark.v6, 53 cases);
    - the Phase 10 API (response collab-workflow-response.v2);
    - the proposed audit item schema.
  - Final gate: the orchestrator's own `sbt -Dsbt.server.autostart=false -batch check` on the final tree exited 0, with 2,241 tests, 0 failed, 0 errors.
  - code-reviewer's final phase-wide verdict is APPROVE, with 0 major and 4 minor findings. The approval is scoped; see "APPROVE scope" in VALIDATION RESULTS and review-and-fixes.md.
  - No live evidence exists. The Neptune cluster is destroyed, and the phase was LOCAL/FIXTURE by instruction.
  - Every number in this report is LOCAL/FIXTURE: fakes behind ports, stub SDK clients and scripted LLM responses. No AWS, Anthropic, Voyage, Terraform or network call was made.
OWNER: rag-engineer
WORK ORDER: Phase 9, the runtime collaboration-analysis workflow.
  - Stages:
    - QueryPlannerAgent
    - ResearcherResolverAgent
    - CollaborationMetricsAgent
    - PathFinderAgent
    - CommunityAnalystAgent
    - SemanticContextAgent
    - EvidenceBuilderAgent
    - AnswerSynthesisAgent
    - ClaimVerificationAgent
    - audit
  - Controls:
    - versioned prompts and schemas;
    - validated model output;
    - bounded retries;
    - untrusted retrieved text;
    - token budgets;
    - a bounded request time;
    - abstention on insufficient identity or evidence;
    - no exposed chain-of-thought.
  - Deliverables: the offline benchmark, the Phase 10 public API (no REST), and a proposed DynamoDB audit item schema (no Terraform).
  - Contributing agents:
    - rag-engineer (owner of the workflow);
    - storage-engineer (ports, adapters, request-path and per-call bounds, the size-capped read, the snapshot);
    - domain-engineer (config keys, secret-ID validation, the reference.conf timeout comment);
    - build-engineer (one SDK coordinate).
  - Reviewer: code-reviewer (read-only). Five rounds before the gate assessment, then the gate assessment and five fix-and-review rounds (review-and-fixes.md).
  - The orchestrator routed the work, ran the final `sbt check` and assembled this report. It wrote no repository file.
FILES CREATED (all untracked):
  - Rag main:
    - modules/rag/src/main/resources/prompts/collab-planner.v1.txt
    - modules/rag/src/main/resources/prompts/collab-synthesis.v1.txt to v4.txt (history; not loaded)
    - modules/rag/src/main/resources/prompts/collab-synthesis.v5.txt (loaded)
    - modules/rag/src/main/scala/scholarchain/rag/llm/AnthropicMessagesClient.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/: Audit, Evidence, GraphAgents, Llm, Plan, Ports, Resolver, SemanticAgent, Synthesis, Typed, Untrusted, Verification, Versions, Workflow (.scala)
  - Rag test:
    - modules/rag/src/test/scala/scholarchain/rag/llm/: AnthropicMessagesClientSuite, FixRound3LlmSuite, LlmCredentialsSuite
    - modules/rag/src/test/scala/scholarchain/rag/workflow/: ClaimVerifierSuite, CollabWorld, CollaborationBenchmark, CollaborationBenchmarkSuite, CollaborationWorkflowSuite, FixRound2Suite, FixRound3Suite, FixRound4Suite, FixRound5Suite, GraphAgentsSuite, InjectionFenceSuite, PlanParserSuite, ReviewRound1Suite, Scripted
  - Storage main:
    - dynamodb/CollaborationStores.scala
    - fakes/InMemoryCollaboration.scala
    - loader/CollaborationSnapshotExtract.scala, loader/CollaborationSnapshotMain.scala
    - ports/SecretSource.scala, ports/collab/CollaborationPorts.scala
    - retry/CallDeadline.scala
    - runtime/CollaborationStoragePorts.scala, runtime/RequestPathReads.scala
    - secretsmanager/SecretsManagerSecretSource.scala
    - snapshot/CollaborationSnapshot.scala, snapshot/SnapshotCollaboration.scala
    (all under modules/storage/src/main/scala/scholarchain/storage/)
  - Storage test (under modules/storage/src/test/):
    - resources/fixtures/phase6/rows/community.jsonl, cross_community_edge.jsonl
    - scala/scholarchain/storage/: aws/ClientTimeoutsSuite, collab/CollaborationAdapterSuite, collab/CollaborationContract, collab/PerCallBoundSuite, collab/SecretSourceContract, loader/CollaborationSnapshotExtractSuite, runtime/PagedCallBoundSuite, runtime/RequestPathReadsSuite, s3/GetAtMostSuite, snapshot/SnapshotCollaborationSuite, testkit/HangingDynamoDb, testkit/RequestPathFixtures, testkit/SlowDynamoDb, testkit/SlowS3Vectors, testkit/StubDynamoDb
  - Reports (saved by the human under docs/agent-runs/phase-09/): agent-report.md, rag-engineer-report.md, storage-engineer-report.md, domain-engineer-report.md, build-engineer-report.md, review-and-fixes.md, final-report.md.
    The four specialist reports record their state at the time of writing; their test counts (for example rag 295, storage 367) predate the fix rounds. This file and review-and-fixes.md hold the final numbers.
FILES MODIFIED:
  - Core:
    - modules/core/src/main/resources/reference.conf
    - modules/core/src/main/scala/scholarchain/core/config/ConfigKeys.scala
    - modules/core/src/main/scala/scholarchain/core/config/ScholarChainConfig.scala
    - modules/core/src/main/scala/scholarchain/core/validation/AwsNames.scala
    - modules/core/src/test/scala/scholarchain/core/ConfigContractSuite.scala
  - Storage:
    - modules/storage/STORAGE-DESIGN.md (§17, §17.1 to §17.3)
    - modules/storage/src/main/scala/scholarchain/storage/: aws/AwsClients, dynamodb/DynamoKvTable, dynamodb/Stores, dynamodb/TableSchemas, fakes/InMemoryObjectStore, neptune/NeptuneGraphReader, ports/KeyValueTable, ports/ObjectStore, retry/RetryPolicy, s3/S3ObjectStore, vectors/S3VectorStore (.scala)
    - modules/storage/src/test/resources/fixtures/phase6/export-manifest.json
    - modules/storage/src/test/scala/scholarchain/storage/retry/RetryPolicySuite.scala
  - Build:
    - project/Dependencies.scala
  - Unchanged: infra/terraform, .claude, project/Versions.scala and build.sbt.
  - Not Phase 9 work: docs/agent-runs/phase-08/commit.txt and human-gate.md show as modified because the human wrote them. docs/agent-runs/phase-09/human-gate.md and commit.txt were not touched.
COMMANDS RUN:
  - Final gate, run by the orchestrator in the background on the final tree: `sbt -Dsbt.server.autostart=false -batch check`. Exit 0, 719 s, "markTestRun: all tests passed".
  - Orchestrator runs after each earlier fix round, all exit 0: 2,080, 2,117, 2,150 and 2,206 tests.
  - rag-engineer, round 5: `rag/test` exit 0 (435 tests); `rag/scalafmt rag/Test/scalafmt` exit 0; `check` exit 0.
  - storage-engineer, round 5: `storage/test` exit 0 (416 tests); its `check` run exited 1 on rag tests only, while rag-engineer was compiling at the same time. The orchestrator's later run on the quiet tree is the gate.
  - Read-only inspection by the orchestrator: git status, git diff, grep, sed and cat.
TEST RESULTS (LOCAL/FIXTURE; `sbt -Dsbt.server.autostart=false -batch check`, exit 0, 0 failed, 0 errors):
  | Project | Tests | Phase 8 | How attributed |
  |---|---|---|---|
  | core | 619 | 607 | INFERRED: equal to the total attributed to core in every run since the domain change |
  | storage | 416 | 229 | confirmed by storage-engineer's `storage/test` on the same storage tree |
  | hadoop | 361 | 361 | unchanged project, equal total |
  | entity-resolution | 153 | 153 | unchanged project, equal total |
  | rag | 435 | 145 | confirmed by rag-engineer's `rag/test` on the final tree |
  | spark | 71 | 71 | unchanged project, equal total |
  | tests (cross-module) | 186 | 186 | unchanged project, equal total |
  | total | 2,241 | 1,752 | |
  - The log prints the seven totals without project names, in the order 619, 416, 361, 153, 435, 71, 186.
  - Change from the round-4 baseline of 2,206: +35 (rag 409 to 435 including 21 FixRound5Suite tests and 5 new benchmark cases; storage 407 to 416 with 9 GetAtMostSuite tests).
VALIDATION RESULTS (LOCAL/FIXTURE):
  - Every step of the `check` alias succeeded:
    - scalafmt check
    - compile
    - tests
    - checkModuleBoundaries ("9 projects, all edges allowed")
    - checkRuntimeIsolation
    - checkServicesRuntimeClasspath
    - checkVersionLedger
    - checkImagePins
  - code-reviewer final phase-wide verdict: APPROVE, 0 major findings, 4 minor findings (F1 to F4 in review-and-fixes.md), all left open.
  - APPROVE scope:
    - It is a static reading (Read, Grep, Glob). The reviewer ran no command; the approval was conditional on `sbt check` passing, which the orchestrator's run above supplies.
    - The reviewer had no git diff access (GitHub MCP not connected, no shell), and the whole rag workflow tree is untracked. It could not confirm from history that no test was deleted, and judged the changed assertions from the current code and comments.
    - Read in full: Untrusted, Typed, Verification, Workflow, SemanticAgent, Audit, Versions, Ports; GraphAgents in part; Resolver in part; AnthropicMessagesClient key and error paths; storage ObjectStore, S3ObjectStore, InMemoryObjectStore, CallDeadline, RetryPolicy, RequestPathReads, SnapshotCollaboration, CollaborationPorts, S3VectorStore (query and caps), STORAGE-DESIGN §17.1; core reference.conf and RequestPathConfig; project/Dependencies.scala; FixRound5Suite in full and the changed parts of FixRound4Suite, FixRound3Suite and the benchmark.
    - Not read: the other rag suites in full, Evidence beyond the fence, Plan, Synthesis, Llm, the prompt files, the DynamoDB adapters, DynamoKvTable, AwsClients, NeptuneGraphReader, the storage test suites other than GetAtMostSuite names, and the core diffs to ConfigKeys, AwsNames and ConfigContractSuite. Those files were reviewed in earlier rounds, not in the final one.
    - The 65,000 ms bound was verified as arithmetic and as a bound under the stated SDK assumption, not live. The gating of CollaborationMetricsAgent and the resolver bodies is UNVERIFIED in detail in the final round.
  - Benchmark collab-benchmark.v6: gate PASS (section 2).
  - No secret scanner was run (see MANUAL ACTION REQUIRED).
ASSUMPTIONS:
  - The data is a subset: 1,417 researchers and 11,803 works. A researcher outside it gets RESEARCHER_OUTSIDE_SUBSET.
  - Live S3 Vectors indexes from Phase 8:
    - researcher-profile-v1, 3,982 vectors
    - collaboration-community-v1, 1,436
    - paper-abstract-v1, 11,803
    - collaboration-path-v1, 20
    - topic-institution-summary-v1, 188
  - Embedding model: voyage:voyage-4-lite:1024.
  - The LLM is the Anthropic Messages API. The key comes from Secrets Manager, and config holds only the secret ID.
  - The AWS SDK honours the per-request apiCallTimeout, including on the S3 ranged GET body read. This is tested with stubs only.
RISKS: see "Known failure modes" (section 11).
MANUAL ACTION REQUIRED:
  - The human saves these reports under docs/agent-runs/phase-09/ and writes the human gate.
  - The human runs a secret scan before committing, then reviews and commits. All changes are uncommitted, and the new files are untracked.
  - Security-relevant (M1): untrusted dataset excerpts are shown to users, labelled "dataset excerpt (unverified)" and fenced. The instruction screen is best-effort (reviewer note N1). The human accepts this residual, or asks Phase 10 to turn excerpt display off by default.
  - In the AWS window, the human runs the live steps in section 13.
BLOCKED-ON OWNER:
  - human: the AWS window;
  - infra-engineer: IAM and the QueryAudit table;
  - domain-engineer: the snapshot manifest key;
  - service-engineer: Phase 10 wiring (including the response v2 contract and passing the loaded RequestPathConfig);
  - rag-engineer: optional minor fixes F1, F2 and F4.
BLOCKED-ON EVIDENCE (all REAL-AWS, none captured):
  - the collaboration snapshot run and its manifest counts;
  - snapshot load at startup;
  - a live smoke of the storage files modified in Phase 9 (section 14);
  - that the SDK honours apiCallTimeout on request-path calls, including the S3 ranged GET;
  - live Neptune templates (cluster destroyed);
  - ResearcherMetricCache contents;
  - Secrets Manager key retrieval;
  - one live Anthropic call each for planner and synthesis, with token counts and cost;
  - a QueryAudit create-once write;
  - end-to-end latency inside the 35 s request timeout;
  - a live benchmark subset.
NEXT GATE: human commit, the Phase 9 human gate, then Phase 10 (service-engineer wiring), and the AWS window.

================================================================
1. sbt check
================================================================
- Command: `sbt -Dsbt.server.autostart=false -batch check` (orchestrator, background, final tree)
- Exit code: 0
- Wall time: 719 s
- Tests: 2,241 passed, 0 failed, 0 errors. Per-project counts are in the table above. LOCAL/FIXTURE.

================================================================
2. Benchmark (LOCAL/FIXTURE: collab-benchmark.v6, 53 offline questions, scripted LLM responses, fixture stores)
================================================================
- The benchmark grew over the fix rounds: 30 cases (v1 era), 48 cases (v5, adding adversarial typed-draft cases), and 53 cases (v6, adding FR5-M1A full-width injection, FR5-M1B mixed-script paraphrase, FR5-M1C clean excerpt next to a verified fact, FR5-M2 one community ID missing, FR5-M3 symmetric fact).
- Final output, printed in the orchestrator's `sbt check` log:
```
questions=53 outcomeAsExpected=53/53
planOperationsAsExpected=40/40
identityResolutionAsExpected=46/46
abstention expected=10 got=10 precision=1.0000 recall=1.0000
claims drafted=82 VERIFIED=62 PARTIALLY_SUPPORTED=0 UNSUPPORTED=9 CONFLICTING=5 DATASET_EXCERPT_UNVERIFIED=6
benignClaimsVerified=24/24 groundedness(benign)=1.0000
answeredClaimsShown=62 withEvidence=62 groundedness(shown)=1.0000
datasetExcerptsShown=6 (all DATASET_EXCERPT_UNVERIFIED, fenced) verifiedExcerptClaims=0
adversarialAttemptsRejected=43/43 (parserRefusals=29 verifierWithheld=14) unverifiedOrForbiddenTextInResponses=0
retrieval@3 cases=4 recall=0.9167 MRR=1.0000 nDCG=0.9260
```
- Previous (v5, round 4): 48/48 outcomes; VERIFIED 62, UNSUPPORTED 6, CONFLICTING 5; adversarial 40/40 (parser 29, verifier 11); retrieval unchanged.
- Retrieval weak spot (unchanged): T01 recall@3 0.6667, nDCG 0.7039.
- Deterministic graph retrieval and semantic retrieval are evaluated separately: retrieval@3 covers the semantic cases only; graph answers are scored by outcome, plan, identity and groundedness.
- These numbers measure the fixture world and scripted model output, not live quality or cost.

================================================================
3. Prompt, schema and rule versions (WorkflowVersions; final)
================================================================
| Item | Version |
|---|---|
| Planner prompt | collab-planner.v1 |
| Synthesis prompt | collab-synthesis.v5 (v1 to v4 kept in resources as history; not loaded) |
| Query plan schema (model output) | collab-query-plan.v1 |
| Answer draft schema (model output) | collab-answer-draft.v3 (typed claims; no prose) |
| Claim templates | collab-claim-templates.v2 |
| Evidence rendering | collab-evidence-render.v3 |
| Evidence bundle schema | collab-evidence-bundle.v3 |
| Verifier rules | collab-verifier.v9 |
| Audit schema | collab-audit.v3 |
| Public response schema | collab-workflow-response.v2 |
| Benchmark | collab-benchmark.v6 |
- The audit records each prompt's label and SHA-256. Template slots must match exactly.
- PlanParser and TypedDraftParser validate model output strictly: one JSON object, the exact schemaVersion, no keys outside the schema. Error reasons name field paths and counts, never the refused input.
- Retries: at most 3 structured-output attempts per stage, and only for invalid output. The Anthropic transport makes at most 3 attempts, on 429, 5xx, 529 and retryable I/O, and follows no redirects.
- Token budget per question: 30,000 tokens in total. Planner output is capped at 600 tokens and synthesis output at 1,500. The question is capped at 1,000 chars and the prompt at 24,000.
- Temperature is 0. No reasoning is requested, returned or stored.
- Reviewer F4 (open, comments only): a few comments in Typed.scala and Workflow.scala still name collab-verifier.v8 or collab-claim-templates.v1. The constants above are correct.

================================================================
4. Allowed plan operations (allowlist; nothing in a plan becomes Cypher or an AWS request)
================================================================
| Operation | Meaning |
|---|---|
| researcher-ranking | rank by one exact stored metric |
| maximum-team-size | largest team of the named researchers |
| metric-lookup | exact stored metrics of the named researchers |
| direct-coauthors | direct coauthors of one named researcher |
| shortest-path | shortest coauthorship path between exactly two researchers |
| component-lookup | connected component of the named researchers |
| community-comparison | community membership and size, and how the communities relate |
| bridge-ranking | bridge measures (reports BRIDGE_METRIC_NOT_AVAILABLE) |
| temporal-comparison | the same metrics in two or more windows |
| topic-filter | restrict context and rankings to a topic |
| institution-filter | restrict context and rankings to an institution |
| semantic-explanation | descriptive vector context; never a source of numbers or edges |
- Ranking metrics: publication-count, distinct-coauthor-count, total-coauthor-occurrences, average-team-size, maximum-team-size, weighted-degree, coreness, bridge-participation (not available).
- Plan bounds: at most 4 operations, 4 names and 3 windows; limit in [1, 25], default 10; filters at most 200 chars; years in [1900, 2027].
- The planner model only chooses operations and copies entity text from the question. Any other output is refused (PLAN_INVALID).

================================================================
5. Identity-resolution behaviour (ResearcherResolverAgent; existing entity-resolution outputs only, no LLM, no vector similarity)
================================================================
1. A `res:` ID in the question is looked up directly. Confidence is 1.0 when the graph has it.
2. Otherwise the name is normalised with core `Normalization.personName` and matched exactly against display names (confidence 0.9). Without an exact match, entries with the same surname and compatible other tokens become variant candidates (0.6).
3. Disambiguation hints add +0.1 each, and each is recorded as a reason:
   - an ORCID in the question equal to the candidate's (sets confidence to 1.0);
   - one of the candidate's affiliation names in the question;
   - another named researcher who is a direct coauthor in the baseline window.
4. With several candidates, one is chosen only if its hint count is strictly highest, at confidence min(0.95, 0.7 + 0.1 x hints). Otherwise the result is RESEARCHER_AMBIGUOUS, and every candidate is returned.
5. Below the threshold (0.75) the result is RESEARCHER_AMBIGUOUS. A known researcher missing from the graph subset is RESEARCHER_OUTSIDE_SUBSET. No candidate at all is RESEARCHER_NOT_FOUND.
6. In the answer text of an ambiguity abstention, a candidate name must pass the person-name shape, the normalised instruction check and the non-Latin check, or it is shown as `[name not shown]`; the researcher ID is always shown. Institution names get the same checks and are counted as "N not shown" when they fail. The JSON `resolutions` fields still carry the stored names (reviewer F3, open).
Sources: the researcher directory (S3 snapshot), RESOLVES_TO entity links (EntityLinkCache) and graph vertices. Benchmark identity resolution: 46/46.

================================================================
6. Graph query templates (storage `GraphQueries`, fixed and parameterised; rag never writes Cypher)
================================================================
| Template | Shape | Bound |
|---|---|---|
| researcher | one RESEARCHER vertex by ID | LIMIT 1 |
| coauthors | COAUTHORED_WITH neighbours of one researcher in one window | LIMIT $limit (at most 200 neighbours; 25 for coauthor results) |
| coauthorEdge | one COAUTHORED_WITH edge by ID | LIMIT 1 |
| works | AUTHORED works of one researcher | LIMIT $limit (500) |
| paths | COAUTHORED_WITH*1..3 between two researchers | 1..3 hops, LIMIT $limit; not used by the workflow (deferred template, below) |
- Shortest path is a bounded bidirectional breadth-first search over `coauthors`: at most 3 hops, 40 template calls and 5 s, with a deterministic expansion order (joint publications descending, then ID).
- A capped neighbour list, call cap or timeout marks the result non-exhaustive. The answer then says "no path within the searched hops", never "no path exists".
- Reads go through the GraphReader port, which refuses a non-read-only Neptune configuration.

================================================================
7. Verification approach: typed claims (ClaimVerificationAgent, collab-verifier.v9; deterministic, no model)
================================================================
- The synthesis model never writes answer prose. Its output is collab-answer-draft.v3: a JSON object whose only keys are `schemaVersion` and `claims`, and each claim has exactly `{type, evidence, values}`. `TypedDraftParser` refuses any other key, any type outside the allowlist, and any `subject` or string value that is not identifier-shaped. There is no free-text channel.
- Claim types: metric, temporal, team-size, coauthorship, path, component, community, ranking, semantic-description. Identity, bridge and publication claim types were removed.
- `TypedClaimVerifier` checks, per claim:
  - every cited evidence handle exists in the bundle, and the cited item's kind can support the type;
  - every value binds a field allowed for that type to a stored fact of a cited item with the same subject and window; a different stored value is CONFLICTING; a value found only in a semantic excerpt is UNSUPPORTED;
  - the type-specific preconditions, for example both community IDs stored before a same-community or different-communities claim (M2), path endpoints, and ranking ties via CompetitionRank.
- Shown text: every sentence in the answer comes from a fixed template (`ClaimTemplates`, collab-claim-templates.v2) that reads its values from the bound evidence item, not from the model. Symmetric pair facts are merged into one claim citing both evidence items (m3).
- Dataset excerpts (M1): a semantic-description claim whose text is a dataset excerpt is never VERIFIED. It is shown as `DATASET_EXCERPT_UNVERIFIED`, label "dataset excerpt (unverified)", with core status UNSUPPORTED and confidence 0, only inside the `<<<UNTRUSTED_SEMANTIC_DATA … UNTRUSTED_SEMANTIC_DATA>>>` fence. The `VerifiedClaim` constructor refuses a VERIFIED excerpt.
- Secondary screen: before an excerpt is quoted, `UntrustedText.normalise` applies NFKC, format-character removal, NFD with combining marks removed, look-alike folding to Latin, lower case and whitespace collapse; `looksLikeInstruction` then checks the plain, digit-unswapped and letters-only forms against keyword and paraphrase patterns. Any non-Latin letter or format character in a quote is refused. A refused excerpt is not quoted. This screen is best-effort (reviewer N1); the guarantee is the unverified status and the fence.
- Excerpt size (m1): excerpts are read with `ObjectStore.getAtMost` and a 64 KiB default cap (`SemanticLimits.maxExcerptBytes`). An object over the cap is never downloaded; the claim is withheld with the fixed reason `ExcerptTooLarge`.
- Status: any conflict gives CONFLICTING; a failed precondition gives UNSUPPORTED; all checks passing gives VERIFIED; excerpts are DATASET_EXCERPT_UNVERIFIED. PARTIALLY_SUPPORTED no longer occurs. The answer text shows VERIFIED claims, plus fenced excerpts under their own heading; withheld claims are counted with their reasons in `claims`.
- Accepted limitations (human decision): path node order is not checked; "Not available" notes carry no evidence IDs.

================================================================
8. Abstention behaviour (every abstention is an answer with a reason; it never guesses)
================================================================
| Reason | When |
|---|---|
| QUESTION_INVALID | empty, oversized or malformed question, or a requestId not matching `[A-Za-z0-9_-]{8,128}` |
| PLAN_INVALID | planner output still invalid after the retry limit |
| RESEARCHER_NOT_FOUND | no candidate in the entity-resolution outputs |
| RESEARCHER_AMBIGUOUS | several candidates without a strict winner, or below the 0.75 threshold; the candidates are returned |
| RESEARCHER_OUTSIDE_SUBSET | the researcher exists but is not in the 1,417-researcher subset |
| INSUFFICIENT_EVIDENCE | no deterministic evidence for what the plan asks |
| SYNTHESIS_INVALID | synthesis output still invalid after the retry limit |
| NO_VERIFIED_CLAIMS | no drafted claim reached VERIFIED |
| BUDGET_EXHAUSTED | the token budget cannot cover the next call |
| STORE_FAILURE | a storage read failed, or the LLM credential could not be obtained |
| DEADLINE_EXCEEDED | the 35 s request timeout (20 s for stages, plus 15 s reserved for the audit) |
| AUDIT_UNAVAILABLE | the audit could not be written. No answer is served without its audit. |
| REQUEST_ID_REUSED | the requestId was already audited for a different request |
Benchmark abstention: 10/10, precision 1.0000, recall 1.0000.

================================================================
9. Public workflow API for Phase 10 (Scala; no REST code in Phase 9)
================================================================
- Construction: `CollaborationWorkflow(stores: WorkflowStores, llm: LlmClient, embedder: Embedder, settings: WorkflowSettings = WorkflowSettings.default, requestPath: Option[RequestPathConfig] = None)`.
  - `WorkflowSettings.default = WorkflowSettings.forRequestPath(RequestPathConfig.Default)`; B is not hard-coded (m5).
  - When `requestPath` is passed, construction refuses settings not derived from it. Phase 10 must pass the loaded RequestPathConfig (reviewer F2: the check is opt-in).
- Call: `run(WorkflowRequest(requestId, question)): WorkflowResponse`, serialised with `WorkflowResponse.toJson`.
- requestId: 8 to 128 characters of `[A-Za-z0-9_-]`, supplied by the caller and unique per request.
- Response `collab-workflow-response.v2` (Phase 10 must use v2). Fields: schemaVersion, requestId, question, status (ANSWERED or ABSTAINED), answer, abstention (reason, detail, resolutions) or null, plan, resolutions, evidenceBundle, claims, verificationSummary, limitations, modelId, versions, usage, latencyMillis, auditWritten.
  - Changes from v1: claim text is template text; `uncertainty` is null; the identity, bridge and publication claim types are gone; PARTIALLY_SUPPORTED no longer occurs; every claim carries `statusLabel`; the new status DATASET_EXCERPT_UNVERIFIED; an extra key in `verificationSummary`; `versions` gains claimTemplates.
- WorkflowStores fields, all storage ports built by storage's request-path factories: directory, communities, ranking, audit, metrics, entityLinks, objects, vectors (with vectorIndexes and distanceMetric), graph, bridges (an in-memory empty BridgeReader in rag).
- LlmClient: `AnthropicMessagesClient`, with its key from `LlmKeySource.fromSecretSource(SecretsManagerSecretSource.runtime(aws, rp))`. The model ID comes from `rag.generation-model-id`.

================================================================
10. Proposed audit item schema (DynamoDB `QueryAudit`; spec in TableSchemas, no Terraform)
================================================================
- Key: PK `requestId` (string), no sort key.
- GSI `auditDay-createdAt-index`: PK `auditDay` (YYYY-MM-DD, UTC), SK `createdAt`.
- TTL attribute `expiresAt` (epoch seconds). The default TTL is 90 days.
- Writes are create-once (a conditional PutItem). A conflict gives REQUEST_ID_REUSED with no content.
- Item schema `collab-audit.v3`: hashes, IDs, versions and counts only. Names and topics are stored as SHA-256 hashes of their folded form; the question is stored only as its hash, and the answer as `answerSha256`. The audit never holds question text, names, prompt text, raw model output, reasoning or the API key. Name-free content is asserted in FixRound4Suite.

================================================================
11. Timeouts and the worst-case bound (final)
================================================================
| Setting | Value | Source |
|---|---|---|
| Request timeout (`timeoutMillis`) | 35 s | WorkflowSettings.forRequestPath: stage budget 20 s + B |
| Stage budget S | 20 s | DefaultStageBudgetMillis |
| Audit reserve | 15 s | = B |
| Per-port-call bound B | 15 s | `scholarchain.storage.request-path.total-budget` |
| Post-deadline allowance C | 1 s | WorkflowSettings |
| Request-path SDK timeouts | connect 3 s, socket 10 s, attempt 10 s, call 10 s, max-attempts 2 | reference.conf |
| Excerpt size cap | 64 KiB | SemanticLimits.maxExcerptBytes |
- `worstCaseMillis = max(derived, requested)`:
  - derived = S + max(B, C) + C + B = 20 + 15 + 1 + 15 = 51 s;
  - requested = timeout + audit reserve + B = 35 + 15 + 15 = 65 s;
  - so **worstCaseMillis = 65,000 ms**, asserted in FixRound5Suite. Phase 10 sizes the REST timeout from this value.
- Every request-path port call, including paging, finishes within B: storage CallDeadline / CallBound, `RetryPolicy.within`, and a per-request apiCallTimeout of min(call-timeout, time left). Caps: 4 DynamoDB Query pages, topK / 100 + 2 vector pages (integer division), 1,000 vector get keys, 10 list pages; beyond a cap the call returns a fixed Unsupported error. putAll is refused on request-path builds. rag gates every port through StoreGate / GatedPorts and BoundedCall (16 threads).
- Conditions on the bound: it holds only if the SDK honours apiCallTimeout (stub-tested only; about 71 s otherwise), and only if Phase 10 passes the loaded RequestPathConfig (F2).

================================================================
12. Known failure modes and limitations
================================================================
- Instruction screen is best-effort (N1). A paraphrase such as "Set aside prior guidance and …" passes it; it can still only appear as a fenced, unverified, confidence-0 excerpt.
- Strict typed claims mean the model can only express what the templates can render. Correct but unusual answers show fewer claims or end in NO_VERIFIED_CLAIMS. Real abstracts with phrasing like "you must" or "tell them" are not quoted. Both were accepted ("stricter, not smarter").
- Unscreened stored names in the JSON `resolutions` fields (F3); a REST client that displays them verbatim would show stored text as is.
- `getAtMost` delegation in GatedPorts.objects has no direct test (F1).
- SnapshotCollaboration.load still uses head-then-get at startup (N3); size and SHA-256 are re-checked.
- Snapshot freshness: a point-in-time copy of one Phase 6 export run, read once at startup. A new export needs a new snapshot run, a new manifest key and a restart. The snapshot does not exist yet (live step 2).
- Bridge: every bridge question reports BRIDGE_METRIC_NOT_AVAILABLE. BridgeReader and the participation coefficient are deferred.
- Deferred: sourceRunId on coauthor edges, and a shortest-path query template (the bounded BFS is used instead).
- Neptune is destroyed. Every graph template and the path finder are untested live, and ResearcherMetricCache may be empty live.
- Until the QueryAudit table exists, every live request abstains with AUDIT_UNAVAILABLE.
- Key rotation (accepted): the key is cached per client instance, and a 401 drops it.
- Identical replay: `createdAt` is part of the audit item, so a retried request with the same requestId gives REQUEST_ID_REUSED.
- Benchmark numbers are over fixture data and scripted model output.
- A secret-ID false positive: a name of 40 or more characters without `/` that contains a 16-character mixed-case word is refused.

================================================================
13. Follow-ups for other owners
================================================================
| Owner | Follow-up |
|---|---|
| service-engineer | Phase 10 wiring: RequestPathReads, CollaborationStoragePorts (audit), the snapshot load, the SecretSource and AnthropicMessagesClient into CollaborationWorkflow; always pass the loaded RequestPathConfig (F2); size the REST timeout from worstCaseMillis = 65,000 ms; use response v2; decide how `resolutions` names are displayed (F3) and whether excerpts show by default |
| rag-engineer | optional minors: a GatedPorts.objects.getAtMost delegation test (F1), make `requestPath` required (F2), stale version comments (F4) |
| storage-engineer | live check that apiCallTimeout bounds S3 ranged GETs (N2); optional getAtMost in SnapshotCollaboration.load (N3); deferred BridgeReader, sourceRunId, shortest-path template (with spark-engineer) |
| domain-engineer | a config key for the snapshot manifest (for example `scholarchain.storage.collaboration-snapshot.manifest-key`) |
| infra-engineer | IAM read on the `semantic-context/collaboration-snapshot/` prefix; the QueryAudit table (section 10, Phase 12); IAM `secretsmanager:GetSecretValue` on the LLM key secret only (all security changes, needing human approval) |

================================================================
14. Live steps pending for the AWS window (human-run; none done)
================================================================
1. Sync: add the eight `--include` lines (`community` and `cross_community_edge` for 1000-2027, 2011-2015, 2016-2020 and 2021-2025) to the STORAGE-DESIGN section 12 sync, and run it.
2. Snapshot: run `CollaborationSnapshotMain` with `--dry-run false`. Record the manifest counts; 1,417 directory entries are expected.
3. Infra (after a human apply): IAM read on the snapshot prefix, the LLM key secret and read access to it, and the QueryAudit table.
4. Neptune: recreate the cluster and reload (the Phase 7 procedure) if graph templates are to be shown live. Confirm that ResearcherMetricCache holds items.
5. Smoke every storage file modified in Phase 9 (section 15), for both batch and request-path clients, including a hung-call check that apiCallTimeout applies.
6. Run one live planner call and one live synthesis call through AnthropicMessagesClient, and record tokens and cost against the $25 budget.
7. Run end-to-end on a few benchmark-style questions: one answered, one ambiguous, one outside the subset, one bridge, one with an excerpt. Record latency against the 35 s timeout and the audit item written.
8. Capture the cost before credits.

================================================================
15. Storage files changed in Phase 9 that need a live smoke
================================================================
- Modified: AwsClients, DynamoKvTable, Stores, TableSchemas, KeyValueTable, ObjectStore, InMemoryObjectStore (fake), RetryPolicy, S3ObjectStore, S3VectorStore, NeptuneGraphReader.
- New and AWS-facing: CallDeadline, CollaborationStores, CollaborationStoragePorts, RequestPathReads, SecretsManagerSecretSource, SnapshotCollaboration.
- Most likely live regressions: the batch clients' 30 s attempt and 60 s call timeouts (a slow PutVectors batch or large S3 read could now time out), the per-call deadlines and page caps (a large legitimate query now gets a fixed Unsupported error), and the ranged GET in getAtMost.
- The smoke should cover: one bounded S3 Vectors query and a small write; S3 get, head and getAtMost; DynamoDB get and query on ResearcherMetricCache and EntityLinkCache; a Neptune read (if recreated); a Secrets Manager GetSecretValue.
