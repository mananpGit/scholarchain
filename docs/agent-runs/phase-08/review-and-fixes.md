STATUS: COMPLETE (code review); BLOCKED-ON (live evidence)
  OWNER: code-reviewer (read-only); the fixes are by their owners as listed
  WORK ORDER: All code-reviewer rounds on the uncommitted Phase 8 tree (HEAD 41bb7eb), the fixes routed after them, and the contract changes the human approved.
  FILES CREATED: none (the reviewer is read-only; the fix files are listed in reports 2 and 3 and the runbook)
  FILES MODIFIED: none by the reviewer
  COMMANDS RUN: the reviewer ran none (Read, Grep and Glob only). The orchestrator ran sbt check three times on the final tree, all exit 0, and gave the logs to the reviewer, who verified the totals from them.
  TEST RESULTS (offline-verified): final run core 607, hadoop 361, storage 229, tests 186, entity-resolution 153, rag 145, spark 71 (INFERRED: the one total left over, not confirmed from its own suite lines).
  1,752 in total, 0 failed.
  1,752 in total, 0 failed. 
  VALIDATION RESULTS: final verdict APPROVE. No open findings. 
  ASSUMPTIONS: The reviewer had no git diff. "No other change" rests on the test-total deltas and on the orchestrator-reported git status.
  RISKS:
    - Round 1 could not confirm by diff that the modified test files ConfigContractSuite and CannedS3VectorsHttp were not weakened (marked UNVERIFIED).
    - The last two docs-only edits (the E8 sentence and the stop triggers) were not re-reviewed by code-reviewer. documentation-engineer replayed them statically.
    - Secret scan: NO secret scanner (for example gitleaks) was run in Phase 8.
      - Secret handling was verified by reading the code: the key comes only from the environment through the two mains, ApiKey is redacted, rejected-response detail is scrubbed, and test keys are
  "test-only-fake-key-000N".
      - Tests also assert the key appears in no output.
      - A gitleaks history scan is still an open item carried from Phase 7.
  MANUAL ACTION REQUIRED: the human runs a secret scan before committing, and records the secrets exception in the human gate.
  BLOCKED-ON OWNER: human (live run, secret scan)
  BLOCKED-ON EVIDENCE: all live items E1 to E14. Criterion 5 enforcement goes to Phase 9.
  NEXT GATE: human commit, then the live runbook run.
  
  --- Review rounds ---
  | Round | Trigger | Findings | Outcome / fixes | Revert proof |
  |---|---|---|---|---|
  | 1 | Full Phase 8 tree after storage, rag A/B, domain and the runbook | REQUEST CHANGES. MAJOR-1: render refusals and not-meaningful records missing from provenance. MINOR-1: attempt ≥100 unparseable, aborted
  attempts unbounded. MINOR-2: ProfileSourceMain accepted unknown flags and defaulted to live. MINOR-3: request-level 400 on a 1–3 text batch dead-lettered. MINOR-4: U+00A0 blanks printed placeholders. Escalation:
  secret source policy. | storage: EnqueueRequest upstream fields, Rejection.stage, attempt parse at any width plus maxAbortedAttemptsPerShard=10, strict parseArgs with dry run as default. rag: canary probe,
  Text.isBlank, ReportOut (exit 2 on an existing file), MAJOR-1 wiring. Secrets escalation resolved by a human decision. | storage: 4 fixes reverted together → exactly 4 tests failed; restored. rag: none run
  (reasoned). |
  | 2 | Re-review with the orchestrator's sbt log | REQUEST CHANGES. MAJOR-R1: runbook step 4 expected text wrong, so its STOP rule would fire on a normal paused run. MINOR-R1: template and renderer tokens not
  bumped after output changes. MINOR-R2: unused ApiKeyLookup.environment read sys.env. Earlier fixes all VERIFIED; the VoyageTextEmbedderSuite change was judged a fair correction and the EmbeddingQueueSuite
  duplicate change a strengthening. | docs: real paused-run text quoted, ledger status `failed` noted as expected, `--git-commit` scope, lease refuses rather than waits. rag: .t3 tokens, rag-render.v2, helper
  removed plus a reflection test. | none |
  | 3 | Final pass on the R-fixes | APPROVE. No findings. Stray Templates.scala.head confirmed absent. | — | — |
  | 4 | Human-requested changes: runbook E3/E6c/E14, semantic-context v2, storage replace test | APPROVE. Nit: garbled E8 sentence. The 500→600 budget change was judged not a weakening. Confirmed replaced keys are
  counted only. Criterion 5 judged partly covered offline. | E8 sentence fixed and the E3/E6c stop triggers added, as docs-only edits approved by the human. Not re-reviewed by code-reviewer. | storage replace
  test: test-only, so no revert applies |
  
  --- Contract changes ---
  Approved explicitly by the human: 
    - VOYAGE_API_KEY env exception, scoped to the two local batch mains.
    - Voyage plus Anthropic instead of Bedrock; no Bedrock adapter; provider, model and dimension stay in config.
    - semantic-context.v1 → v2, with the descriptive-numbers note (requested).
    - Runbook evidence items E3 replaced/metadataUpdated, E6c and E14, the E8 fix, and the new stop triggers.
    - Replaced keys recorded as counts only, with no key list.
  Routed by the orchestrator and reviewed by code-reviewer, but NOT individually approved by the human. These are pending the human's review at commit:
    - core ChunkingConfig plus two keys;
    - TextEmbedder port;
    - EnqueueRequest upstream fields;
    - Rejection.stage;
    - IngestOptions.maxAbortedAttemptsPerShard;
    - StoragePorts factory;
    - VectorCount; 
    - LoadRecorder _config.json sidecar;
    - embedding model version format provider:model:dimension;
    - template .t3 and renderer v2;
    - ProfileSourceMain dry run by default.
