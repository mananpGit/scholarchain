STATUS: BLOCKED-ON
  OWNER: orchestrator (main session)
  WORK ORDER: Phase 8. Build the embedding and S3 Vectors ingestion path into the five existing indexes (researcher-profile-v1, collaboration-community-v1, paper-abstract-v1, collaboration-path-v1,
  topic-institution-summary-v1). Storage and rag work went out as separate work orders. Live AWS ingestion of at least 10,000 vectors is a human step run from an agent-written runbook. The orchestrator only
  routes: it authored no artifact.
  FILES CREATED: none (the orchestrator has no write territory)
  FILES MODIFIED: none
  COMMANDS RUN:
    - Read-only inspection: ls, find, grep, sed -n, cat, head, git status --porcelain (all exit 0).
    - sbt -batch check, three times on the final tree, all exit 0. These were orchestrator-run, so code-reviewer could verify the logs.
    - ListAgents status checks.
    - Refused by the agent fence; not retried in another form:
      - two background wait loops (command substitution, until-loop);
      - an awk and a for-loop used to attribute test totals;
      - three writes to session memory outside the repository.
  TEST RESULTS (offline-verified; final orchestrator-run sbt check, exit 0, 0 failures):
    core 607 | hadoop 361 | storage 229 | tests (cross-module) 186 | entity-resolution 153 | rag 145 | spark 71 | total 1,752
    How each total was attributed:
    - core, hadoop, tests, entity-resolution and rag: confirmed by summing that package's per-suite lines in the log.
    - storage 229: by elimination. Its visible suite lines already exceed 71, and the summary was cut off before the last ones.
    - spark 71: INFERRED. It is the one total left over; it was not confirmed from spark's own suite lines (only one spark suite line matched).
  VALIDATION RESULTS (offline-verified, from the same run):
    - checkModuleBoundaries: all edges allowed
    - checkVersionLedger: 335 files clean
    - checkRuntimeIsolation: 35 rag/services files free of loader and DuckDB
    - checkServicesRuntimeClasspath: no STS in rag or services
    - The only change outside modules/{core,storage,rag} is the new docs/operations runbook. infra/terraform, .claude and the build files are unchanged.
  ASSUMPTIONS:
    - Module seam, decided by the orchestrator:
      - storage owns extraction, the S3 manifest queue, text storage, the vector writer, RunLedger, the TextEmbedder port and the runtime port factory;
      - rag owns templates, chunking, model versioning, the Voyage adapter and the two entry points.
      The reason is that rag may not reference storage.loader or build AWS clients.
    - Embedding model version = provider:model:dimension. Template and chunker versions go in the renderer version.
  RISKS:
    - Gate criterion 5 is only PARTLY covered offline. The semantic context states that numbers are descriptive, and this is tested. Enforcement is deferred to Phase 9.
    - The Stop hook repeatedly re-showed stale sbt failures while agents were mid-edit, and the fence stopped the orchestrator from waiting in-process. This was a process cost only; no work was affected.
    - The carry-forward requirements ($25 budget, evidence labelling, Bedrock deferral) were not saved to session memory, because the fence refused the write.
  MANUAL ACTION REQUIRED:
    - The human writes the Phase 8 human gate under docs/agent-runs/ (no agent owns that path), recording the secrets exception.
    - The human reviews and commits, including the untracked docs/operations/.
    - The human runs the runbook live (steps 1 to 7) and captures E1 to E14.
  BLOCKED-ON OWNER: human (live AWS ingestion, smoke, and cost capture)
  BLOCKED-ON EVIDENCE (needs the live AWS run):
    - the 10,000-vector minimum (first tested by the step 3 dry run);
    - throughput (E1); rejected records (E2a to E2c); duplicate and replace handling (E3);
    - query latency (E4); index counts (E5); stored metadata and text integrity (E6b, E6c);
    - live model and renderer versions (E7, E8); provenance URIs (E10); run identity (E11); smoke ranks (E12);
    - cost (E13); S3 object counts (E14).
  NEXT GATE: human review and commit, the human gate entry, then the live runbook run.
  --- Routing record ---
  Work orders, in order:
   1. storage-engineer: ingestion path (extraction, S3 manifest queue, text store, TextEmbedder port, driver, metadata check, latency sampler). Ran in parallel with order 2.
   2. rag-engineer Part A: templates, chunking, model versioning, Voyage client, semantic-context format, offline smoke and live smoke spec.
   3. domain-engineer: core config keys rag.chunking.max-tokens and overlap-tokens (requested by rag Part A). Ran in parallel with order 4.
   4. rag-engineer Part B: wiring to storage, VoyageTextEmbedder adapter, SemanticIngestMain, SemanticSmokeMain, runbook text. This order came back BLOCKED-ON storage (no runtime port factory).
   5. storage-engineer follow-up: StoragePorts runtime factory, bounded countVectors, renderer version in _config.json.
   6. rag-engineer Part B follow-up: wire StoragePorts, real index counts, credential refusal (exit 6), revised runbook text.
   7. documentation-engineer: runbook at docs/operations/phase-08-vector-ingestion-runbook.md. Ran in parallel with the first code review.
   8. Fix rounds after each code-reviewer round (see review-and-fixes).
   9. Human-requested additions:
      - runbook items E3, E6c and E14;
      - semantic-context v2 note and tests;
      - a storage replace test;
      - the E8 sentence fix and two new stop triggers.
  Fixes routed in between: storage formatting and a test compile error; rag fixture mismatch; version-ledger literals in rag tests.

  Human decisions:
   - Secrets: VOYAGE_API_KEY from the environment is approved as an exception, only for the local, human-run batch mains (SemanticIngestMain, SemanticSmokeMain). It is not a constitutional amendment. Deployed
  services must use Secrets Manager. It is to be recorded in the Phase 8 human gate.
   - Bedrock: the instructor approved Voyage for embeddings and the Anthropic API for synthesis. No approval file is to be created. No Bedrock adapter is built. Provider, model and dimension stay config-driven.
  The deferral is recorded as a limitation.
   - Carry-forward requirements:
     - all other components deployed and shown working on AWS;
     - evidence labelled REAL-AWS vs LOCAL/FIXTURE;
     - a reproducible repo with no secrets;
     - a $25 total budget (AWS before credits + Voyage + Anthropic), tracked separately and in total.
   - Replaced vector keys stay recorded as counts only; no key list.
   - Runbook: the E8 sentence fix and the E3 and E6c stop triggers were approved.

  Gate criterion 5 (exact counts, paths, components and bridge metrics come from graph or metric stores):
    PARTLY covered offline. Enforcement is deferred to Phase 9, which requires:
    (a) query routing of exact-value questions to Neptune and DynamoDB through storage adapters;
    (b) evidence bundles that cite those store reads;
    (c) claim verification that rejects numbers supported only by vector excerpts, with adversarial tests;
    (d) a source and store for bridge metrics (bridgeScore is empty and the bridge.* config is CHANGE_ME);
    (e) a live check against Neptune and DynamoDB.
