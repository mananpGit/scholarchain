STATUS: COMPLETE (offline, LOCAL/FIXTURE)
  OWNER: rag-engineer
  WORK ORDER: Phase 9 rag.
    - The collaboration-analysis workflow (planner, resolver, metrics, path finder, community analyst, semantic context, evidence builder, synthesis, verifier, audit).
    - The Anthropic Messages adapter, with the key from a SecretSource.
    - Versioned prompts and schemas.
    - The 30-question offline benchmark with scripted LLM responses.
    - The Phase 10 public API.
    - Review fixes F1 to F5, parser text, R1, R3, R4 and T1.
    modules/rag/** only. No live Anthropic, Voyage or AWS call.
  FILES CREATED (all new in Phase 9):
    - modules/rag/src/main/resources/prompts/collab-planner.v1.txt
    - modules/rag/src/main/resources/prompts/collab-synthesis.v1.txt (history; not loaded)
    - modules/rag/src/main/resources/prompts/collab-synthesis.v2.txt
    - modules/rag/src/main/scala/scholarchain/rag/llm/AnthropicMessagesClient.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Audit.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Evidence.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/GraphAgents.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Plan.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Ports.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Resolver.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/SemanticAgent.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Synthesis.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Verification.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Versions.scala
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala
    - modules/rag/src/test/scala/scholarchain/rag/llm/AnthropicMessagesClientSuite.scala
    - modules/rag/src/test/scala/scholarchain/rag/llm/LlmCredentialsSuite.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/ClaimVerifierSuite.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/CollabWorld.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/CollaborationBenchmark.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/CollaborationBenchmarkSuite.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/CollaborationWorkflowSuite.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/GraphAgentsSuite.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/PlanParserSuite.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/ReviewRound1Suite.scala
    - modules/rag/src/test/scala/scholarchain/rag/workflow/Scripted.scala
  FILES MODIFIED: none relative to HEAD (no Phase 8 rag file was changed).
  COMMANDS RUN:
    - sbt rag/compile, rag/test, rag/testOnly (ClaimVerifierSuite, CollaborationBenchmarkSuite and others), rag/Test/scalafmt, rag/Test/scalafmtCheck, and sbt check.
    - Intermediate failures, all fixed:
      - the verifier flagged "one" in benchmark M02;
      - an excerpt-only number got PARTIALLY_SUPPORTED instead of a hard reject;
      - a widened collaboration rule broke P04 and was reverted;
      - a transient NoClassDefFoundError came from concurrent storage edits;
      - one scalafmt line.
    - T1 final runs:
      - `sbt -batch "rag/testOnly scholarchain.rag.workflow.ClaimVerifierSuite"`: exit 0, 43/43.
      - `sbt -batch rag/test`: exit 0, 295/295.
      - With a temporary `membershipHolds` mutation, the suite exited 1 (2 of 43 failed). The file was then restored: cmp exit 0, equal SHA-256.
  TEST RESULTS (LOCAL/FIXTURE): rag 295 passed, 0 failed (Phase 8: 145). The full `sbt -batch check` exited 0 with 2,052 tests.
  VALIDATION RESULTS (LOCAL/FIXTURE): benchmark, from CollaborationBenchmarkSuite after the R4 fix. T1 was test-only, so these are unchanged.
    | Metric | Result |
    |---|---|
    | Outcomes | 30/30 |
    | Plan operations | 20/20 |
    | Identity resolution | 24/24 |
    | Abstention | 7/7 (precision 1.0000, recall 1.0000) |
    | Claims drafted | 33 (VERIFIED 27, PARTIALLY_SUPPORTED 0, UNSUPPORTED 5, CONFLICTING 1) |
    | Benign groundedness | 19/19 |
    | Shown claims with evidence | 27/27 |
    | Adversarial claims rejected | 6/6, with 0 leaks |
    | Retrieval@3 | recall 0.9167, MRR 1.0000, nDCG 0.9260 |
    | Calls | llmCalls 58, graphReads 171 |
    | Approx tokens (scripted) | in 49,635 / out 4,427 |
    Retrieval and groundedness here are over the fixture world (CollabWorld) and scripted model output. They are not live quality numbers.
  ASSUMPTIONS:
    - The model ID comes from `rag.generation-model-id`, and the key secret ID from `rag.llm.api-key-secret-id`. Both are CHANGE_ME in reference.conf, meaning unset.
    - Token counts are the provider's when reported, else ceil(chars / 4).
  RISKS: see final-report.md, "Known failure modes".
  MANUAL ACTION REQUIRED: none for rag. Live Anthropic smoke happens in the AWS window.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: live LLM behaviour and cost (AWS window)
  NEXT GATE: Phase 10 wiring by service-engineer.

  --- What was built ---
  Prompt and schema versions (`WorkflowVersions.all`):
    - plannerPrompt collab-planner.v1
    - synthesisPrompt collab-synthesis.v2
    - queryPlanSchema collab-query-plan.v1
    - answerDraftSchema collab-answer-draft.v2
    - evidenceRendering collab-evidence-render.v1
    - evidenceBundleSchema collab-evidence-bundle.v1
    - verifierRules collab-verifier.v4
    - auditSchema collab-audit.v1
    - responseSchema collab-workflow-response.v1
  Each prompt template's SHA-256 is recorded in the audit, so an edit without a version bump is visible. Template slots must match exactly; a missing or unknown slot is refused.

  LLM controls:
    - StructuredRetryPolicy: at most 3 attempts per stage, range [1, 5]. Only malformed or invalid output is retried.
    - Anthropic transport retry: at most 3 attempts, range [1, 6], on 429, 5xx, 529 and retryable transport errors. It never follows redirects.
    - TokenBudget:
      - question 1,000 chars;
      - prompt 24,000 chars;
      - planner output 600 tokens;
      - synthesis output 1,500 tokens;
      - 30,000 tokens in total per question, across every call and retry. A call that would start above the total is not sent.
    - Temperature 0.
    - No reasoning is requested or stored. The audit holds no prompt text, raw model output or API key.
    - Retrieved text is untrusted:
      - The planner sees only the question.
      - Excerpts reach synthesis only as data in the evidence rendering.
      - Benchmark ADV02 (injection in an excerpt) and ADV04 (planner injection) cover this.
