STATUS: COMPLETE (offline, LOCAL/FIXTURE)
  OWNER: domain-engineer
  WORK ORDER: Phase 9 core config contracts, in modules/core/** only:
    - the optional `scholarchain.rag.llm.api-key-secret-id` key (human message 2);
    - refusal of key-shaped secret IDs (review F6);
    - the `scholarchain.storage.request-path` section for bounded request-path reads (review R2, human message 3).
  FILES CREATED: none
  FILES MODIFIED:
    - modules/core/src/main/resources/reference.conf
    - modules/core/src/main/scala/scholarchain/core/config/ConfigKeys.scala
    - modules/core/src/main/scala/scholarchain/core/config/ScholarChainConfig.scala
    - modules/core/src/main/scala/scholarchain/core/validation/AwsNames.scala
    - modules/core/src/test/scala/scholarchain/core/ConfigContractSuite.scala (tests added)
  COMMANDS RUN: core-scoped sbt test runs and sbt check. domain-engineer reported exit 0 on its final run of each order, and the orchestrator's final `sbt -batch check` on the final tree exited 0.
  TEST RESULTS (LOCAL/FIXTURE): core 619 passed, 0 failed (Phase 8: 607). This total is INFERRED by elimination from the final orchestrator-run `sbt -batch check` (exit 0); see agent-report.md.
  VALIDATION RESULTS (LOCAL/FIXTURE): the config contract tests cover:
    - defaults;
    - environment overrides;
    - CHANGE_ME as unset;
    - refusal of key-shaped secret IDs, with no value in the reason;
    - duration bounds;
    - attempt bounds;
    - the timeout ordering rule.
  ASSUMPTIONS: secret IDs are Secrets Manager names or ARNs made of words or paths.
  RISKS:
    - Known false positive: a secret name of 40 or more characters without `/` that contains a 16-character mixed-case word is refused. Use a path-style name instead.
  MANUAL ACTION REQUIRED: none
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: follow-up, the snapshot manifest key (below).

  --- Keys ---
  | Key | Default | Environment | Rule |
  |---|---|---|---|
  | scholarchain.rag.llm.api-key-secret-id | CHANGE_ME (unset) | SCHOLARCHAIN_LLM_API_KEY_SECRET_ID | a Secrets Manager name or ARN, never a key; key-shaped values refused (`AwsNames.secretIdProblem`) |
  | scholarchain.storage.request-path.connect-timeout | 3s | SCHOLARCHAIN_STORAGE_REQUEST_PATH_CONNECT_TIMEOUT | > 0, at most 10 minutes |
  | scholarchain.storage.request-path.socket-timeout | 10s | SCHOLARCHAIN_STORAGE_REQUEST_PATH_SOCKET_TIMEOUT | > 0, at most 10 minutes |
  | scholarchain.storage.request-path.attempt-timeout | 10s | SCHOLARCHAIN_STORAGE_REQUEST_PATH_ATTEMPT_TIMEOUT | > 0, at most 10 minutes |
  | scholarchain.storage.request-path.call-timeout | 10s | SCHOLARCHAIN_STORAGE_REQUEST_PATH_CALL_TIMEOUT | > 0, at most 10 minutes |
  | scholarchain.storage.request-path.max-attempts | 2 | SCHOLARCHAIN_STORAGE_REQUEST_PATH_MAX_ATTEMPTS | in [1, 5] |
  | scholarchain.storage.request-path.total-budget | 15s | SCHOLARCHAIN_STORAGE_REQUEST_PATH_TOTAL_BUDGET | > 0, at most 10 minutes |
  Ordering rule: connect-timeout <= attempt-timeout <= call-timeout <= total-budget.
  The 10-minute cap exists because an absurd duration was being saturated silently; such a value is now refused.

  Key-shaped secret-ID rule (`AwsNames.secretIdProblem`). Applied to the name, or to the part after `:secret:` in an ARN. A value is refused if:
    1. it starts with a known key prefix (`sk-` or `pa-`, any case);
    2. it contains a run of 32 or more letters and digits;
    3. it is not an ARN, has no `/`, is 40 or more base64url characters, and contains a 16-character mixed run.
  The reason never contains the value.

  --- Follow-up (not done in Phase 9) ---
  - A config key for the collaboration snapshot manifest, for example `scholarchain.storage.collaboration-snapshot.manifest-key`. Until it exists, the caller passes `manifestKey` explicitly.
