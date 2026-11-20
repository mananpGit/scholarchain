STATUS: BLOCKED-ON
  OWNER: rag-engineer
  WORK ORDER: Phase 8 rag, done in several orders:
    - Part A: deterministic templates, chunking policy, embedding model versioning, Voyage client (JDK HttpClient, key from VOYAGE_API_KEY only), compact semantic-context format, offline retrieval smoke tests, and
  a live smoke-query spec.
    - Part B: mapping storage profile sources to facts, the VoyageTextEmbedder adapter, SemanticIngestMain and SemanticSmokeMain, StoragePorts wiring, and ChunkingConfig wiring.
    - Review fixes.
    - Human-requested semantic-context v2.
    modules/rag/** only. No live Voyage or AWS calls.
  FILES CREATED (the module was empty before Phase 8):
    modules/rag/src/main/scala/scholarchain/rag/
      text/Text.scala
      render/{Facts,Templates}.scala
      chunk/Chunker.scala
      embedding/{EmbeddingModelVersion,Embedder,ApiKey,HttpTransport,VoyageClient}.scala
      context/SemanticContext.scala
      semantic/SemanticDocuments.scala
      smoke/{LiveSmokeSpec,SemanticSmoke,SemanticSmokeMain}.scala
      ingest/{ProfileSourceFacts,SemanticRender,VoyageTextEmbedder,Backends,SemanticIngest,SemanticIngestMain,ReportOut}.scala
    modules/rag/src/main/resources/scholarchain/rag/smoke/live-smoke-queries.conf
    modules/rag/src/test/scala/scholarchain/rag/
      RagFixtures.scala
      render/RenderingSuite.scala
      chunk/ChunkerSuite.scala
      semantic/SemanticDocumentsSuite.scala
      embedding/VoyageClientSuite.scala
      context/SemanticContextSuite.scala
      smoke/{HashingEmbedder,RetrievalSmokeSuite,LiveSmokeSpecSuite,SemanticSmokeSuite}.scala
      ingest/{ProfileSourceFixtures,ProfileSourceFactsSuite,SemanticIngestSuite,VoyageTextEmbedderSuite}.scala
  FILES MODIFIED: none relative to HEAD. All rag files are new.
  COMMANDS RUN:
    - sbt rag/compile, rag/scalafmtAll, rag/Test/scalafmtAll, rag/test, rag/testOnly and sbt check. Intermediate failures were fixed:
      - storage formatting outside rag territory, left to storage;
      - stale PersonRef fixtures;
      - version-ledger literals in tests;
      - two wrong test expectations;
      - an enum override clash;
      - a wrong failure-text assertion;
      - one budget test.
    - Final sbt check runs: exit 0.
    - Read-only greps of core and storage, plus aws-docs reads for list-vectors and get-vectors.
    - No revert proofs were run. The claim that the new tests "fail without the change" rests on reasoning and on assertions of exact new text, not on a revert run.
  TEST RESULTS (offline-verified):
    - rag 145 tests passed, 0 failed, in the final orchestrator-run sbt check (exit 0). Confirmed by summing rag's suite lines in the log.
    - The count went 0 → 77 → 122 → 129 → 137 → 140 → 142 → 145.
    - Offline retrieval smoke on a synthetic fixture (deterministic HashingEmbedder over the in-memory vector store):
      - expected researcher pairs rank top-2 in 3 of 3 queries;
      - author first in 2 of 2;
      - community and topic neighbours first in 4 of 4;
      - self-retrieval rank 1 in 12 of 12.
    - These figures are LOCAL/FIXTURE, not retrieval quality on real embeddings.
  VALIDATION RESULTS (offline-verified):
    - checkVersionLedger 335 clean; checkRuntimeIsolation 35 files clean.
    - rag imports no storage.loader, no DuckDB and no AWS SDK. Live ports come only from StoragePorts.fromConfig.
  ASSUMPTIONS:
    - Voyage request and response format and limits (input_type, output_dimension, truncation=false, 1,000 texts / 1M tokens per request, 32k context) were not verified against Voyage's docs. They are stated as
  assumptions.
    - Token estimate = ceil(code points / 3), deliberately conservative.
    - Community algorithm = label propagation.
    - Path statuses are mapped from Phase 6 strings, and unknown statuses are refused.
  RISKS:
    - The live smoke anchors are ID prefixes not yet proven to be in the Neptune subset. The human resolves them.
    - The real unit count is unknown until the step 3 dry run. The main exits 3 below 10,000, and the override is off.
    - Flagged researchers (coreContractViolation) render with no data-quality note.
    - Gate criterion 5 is only partly covered (see below).
  MANUAL ACTION REQUIRED: the human runs the runbook steps 3 to 6 with exported environment credentials (AWS_PROFILE gives exit 6) and VOYAGE_API_KEY set in the shell only.
  BLOCKED-ON OWNER: human (live run). Phase 9 rag work for criterion 5 enforcement.
  BLOCKED-ON EVIDENCE (needs the live AWS run):
    - meaningful unit count ≥ 10,000 (dry run);
    - live embedding through Voyage;
    - E7 model version in live reports;
    - E8 renderer version on the live queue;
    - smoke ranks (E12);
    - latency (E4);
    - index counts (E5);
    - retrieval and groundedness metrics on real embeddings (not run; no recall@k, MRR, nDCG or groundedness exists yet).
  NEXT GATE: human dry run, one-shard smoke, full run, SemanticSmokeMain. Then the live retrieval and groundedness evaluation.

  --- Role-specific ---
  Versions:
    - Template tokens: all six at .t3 (researcher-profile, collaboration-community, paper-summary, paper-abstract, collaboration-path, topic-institution-summary).
    - Renderer version for --types all: rag-render.v2+researcher-profile.t3+collaboration-community.t3+paper-summary.t3+collaboration-path.t3+topic-institution-summary.t3+chunk.single1+abstracts-disabled
    - Embedding model version: voyage:voyage-4-lite:1024 (provider:model:dimension, from rag.embedding.*).
    - Semantic-context format: semantic-context.v2.
  Chunking:
    - Generated profiles are single-chunk (chunk.single1).
    - Longer permitted text uses a deterministic, sentence-boundary, token-approximate splitter, configured by core ChunkingConfig (rag.chunking.max-tokens 512, overlap-tokens 64).
    - Out-of-range values are refused, never clamped.
  paper-abstract-v1:
    - Holds GENERATED paper summaries (paper-summary.t3), with AbstractTextPolicy.Disabled.
    - The real abstracts (license uncleared) are not used.
    - No citation text appears while the count is null.
  Voyage adapter:
    - 429, 5xx, timeouts and exhausted retries → Transient.
    - 401, 403 and a missing key → Fatal.
    - A 400 triggers a canary probe. If the canary is also refused, the error is Fatal; otherwise bounded bisection gives InvalidInput, with at most 1+16 extra calls.
    - The key is held in ApiKey with a redacted toString. The only factory is fromEnvironment(lookup), called by the two mains, and a reflection test enforces this.
  Entry-point exit codes:
    - 0 ok, 1 failure, 2 usage, config or report-out, 3 below 10,000 units, 5 paused or incomplete (the expected one-shard smoke), 6 credentials refused.
  Criterion 5:
    - PARTLY covered offline. Line 2 of every context states that excerpt numbers are DESCRIPTIVE and that exact values come only from Neptune and DynamoDB. It is budget-reserved and forgery-proof, and tested.
    - Deferred to Phase 9:
      - query routing to Neptune and DynamoDB;
      - evidence-bundle citations of store reads;
      - rejection of numbers supported only by vector excerpts, with adversarial tests;
      - a bridge-metric source;
      - a live check.
