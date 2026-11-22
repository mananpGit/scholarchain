STATUS: COMPLETE (offline, LOCAL/FIXTURE); live evidence pending the AWS window
  OWNER: orchestrator (main session)
  WORK ORDER: Phase 9, the runtime ScholarChain collaboration-analysis workflow.
    - The stages, in order:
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
    - It runs on versioned prompts and schemas, validated model output, bounded retries, token budgets, abstention, and no exposed chain-of-thought.
    - A 30-question offline benchmark uses scripted LLM responses.
    - Also delivered: the Phase 10 public API (no REST code) and a proposed DynamoDB audit item schema (no Terraform).
    - Everything is LOCAL/FIXTURE:
      - The Neptune cluster is destroyed, and there was no live AWS in this phase.
      - No Anthropic, Voyage, AWS or network call was made by any agent or by the orchestrator.
    - The orchestrator only routed work and authored no artifact. The reports in this directory were drafted in the session scratchpad at the human's request and are saved by the human.
  FILES CREATED: none (the orchestrator has no write territory). See final-report.md for the full file list.
  FILES MODIFIED: none
  COMMANDS RUN:
    - Read-only inspection: ls, cat, sed -n, grep, wc, git status --porcelain, git diff --stat, git diff (all exit 0).
    - sbt -batch check, run in the background on the tree of each round; the final run on the final tree exited 0.
    - Refused by the agent fence and not retried in another form:
      - a shell redirect of the sbt log to the scratchpad;
      - an awk filter over git status.
  TEST RESULTS (LOCAL/FIXTURE; final orchestrator-run `sbt -batch check`, exit 0, 839 s, 0 failed, 0 errors):
    core 619 | hadoop 361 | storage 367 | spark 71 | rag 295 | entity-resolution 153 | tests (cross-module) 186 | total 2,052
    How each total was attributed:
    - The log prints seven "Passed: Total" lines without project names, in the order 619, 361, 367, 71, 295, 153, 186.
    - hadoop 361, spark 71, entity-resolution 153 and tests 186: these equal their Phase 8 totals, and no file in those projects changed.
    - rag 295: confirmed by rag-engineer's separate `sbt -batch rag/test` run on the same final tree (295/295).
    - core 619 and storage 367: INFERRED by elimination. They are the two totals left. Each is above its Phase 8 value (607 and 229), and both modules gained tests.
  VALIDATION RESULTS (LOCAL/FIXTURE, from the same run): every step of the `check` alias succeeded:
    - scalafmt check
    - compile
    - all tests
    - checkModuleBoundaries
    - checkRuntimeIsolation
    - checkServicesRuntimeClasspath
    - checkVersionLedger
  The orchestrator's log filter kept only the "[success]" lines; their count matches the alias steps, and exit 0 means none failed.
  ASSUMPTIONS:
    - Module seam, decided by the orchestrator:
      - rag owns the workflow, prompts, verifier, the Anthropic adapter and the benchmark;
      - storage owns every port trait, fake and AWS adapter, plus the request-path builders and the snapshot;
      - core owns the config keys and secret-ID validation;
      - build owns the one new SDK coordinate.
    - The workflow API is a Scala call (`CollaborationWorkflow.run(WorkflowRequest)` returning `WorkflowResponse.toJson`), not REST. Phase 10 maps HTTP onto it.
  RISKS: see final-report.md, "Known failure modes". The three the human asked to be stated exactly are:
    - the boundary of the "value on each side" check;
    - snapshot freshness;
    - the stricter verifier withholding more of the model's wording.
  MANUAL ACTION REQUIRED:
    - The human saves these reports under docs/agent-runs/phase-09/ (no agent owns that path).
    - The human reviews and commits; all changes are uncommitted.
    - The human runs a secret scan before committing.
    - The live steps for the AWS window are in final-report.md.
  BLOCKED-ON OWNER: human (AWS window); infra-engineer and domain-engineer follow-ups (final-report.md)
  BLOCKED-ON EVIDENCE: all live evidence (final-report.md, "Live steps pending for the AWS window")
  NEXT GATE: human review and commit, the Phase 9 human gate, then the AWS window.

  --- Routing record ---
  Work orders, in order:
   1. rag-engineer: the whole workflow, the Anthropic adapter, prompts, verifier, audit, the benchmark and the public API. Its first report listed the storage, core and build needs.
   2. storage-engineer (human message 2): four collaboration ports, each with a fake and a DynamoDB adapter:
      - ResearcherDirectory
      - CommunityReader
      - MetricRanking
      - QueryAuditStore
      Also a Secrets Manager SecretSource and explicit client timeouts. No Terraform.
   3. domain-engineer (human message 2): `scholarchain.rag.llm.api-key-secret-id`.
   4. build-engineer (human message 2): the Secrets Manager SDK coordinate, because storage's SecretSource adapter needs it. The existing AWS SDK version key was reused, so dependency-updater had nothing to change.
   5. rag-engineer: rewired from its own placeholder port types to storage's ports.
   6. code-reviewer round 1, then fixes F1 to F6 (rag, storage, core).
   7. code-reviewer round 2, which returned R1, R2 and R3.
   8. Human message 3 authorized:
      - rag R1 and R3, made stricter rather than smarter;
      - storage R2, with timeouts from config;
      - domain-engineer request-path config keys;
      - a table analysis (five lines each), which replaced the two proposed tables with an S3 snapshot.
   9. code-reviewer round 3, which returned R4.
  10. Human message 4 authorized the narrow R4 fix (rag). code-reviewer round 4 found R4 fixed with no regressions, and returned T1 (test-only).
  11. Human message 5 authorized T1 (rag, test-only). code-reviewer round 5 (T1 and regressions only) returned APPROVE.
  Fixes routed in between, all closed by their owners before they reported:
    - stop-hook failures from agents still mid-edit;
    - a storage scalafmt failure;
    - a type shadowing between storage.ports and rag test types, fixed by moving the types to storage.ports.collab;
    - a rag benchmark wording fix (M02);
    - a transient NoClassDefFoundError during concurrent storage edits.

  Human decisions recorded:
    - The bridge metric is reported as BRIDGE_METRIC_NOT_AVAILABLE. No invented score and no Spark computation.
    - Entity resolution uses existing outputs only, with no LLM adjudication.
    - Deferred and recorded as known limitations:
      - BridgeReader, and loading the participation coefficient;
      - sourceRunId on coauthor edges;
      - a shortest-path query template.
    - Key rotation is an accepted limitation: a rotated key that does not trigger a 401 is picked up on redeploy.
    - The R1, R3 and R4 fixes are "stricter, not smarter": a claim that cannot be bound precisely is UNSUPPORTED.
    - Request-path timeouts come from config, with defaults generous enough for a cold Neptune query.
    - Tables: the existing-store analysis came first, and the fewest new live steps were preferred. Result: an S3 snapshot instead of the ResearcherDirectory and CollaborationAggregates tables.
  Review-round count: the human asked for "all 4 review rounds". Five code-reviewer rounds ran; see review-and-fixes.md.

  Gate criterion 5 (exact counts, paths, components and bridge metrics come from graph or metric stores, never from vectors):
    COVERED OFFLINE (LOCAL/FIXTURE).
    - Verifier rule 2 makes a number backed only by a semantic excerpt UNSUPPORTED.
    - Rule 3 binds every number to a stored value for the researcher and metric named in its clause.
    - Rule 7 needs ranking, component, community, path or bridge evidence about the named researchers.
    - Bridge claims cannot verify while BRIDGE_METRIC_NOT_AVAILABLE.
    - Adversarial tests:
      - benchmark ADV01 to ADV05;
      - the ClaimVerifierSuite counterexamples from rounds 1 to 4.
    - The live check against Neptune and DynamoDB is pending the AWS window.
