STATUS: COMPLETE (offline, LOCAL/FIXTURE)
  OWNER: build-engineer
  WORK ORDER: Phase 9. Add the AWS SDK Secrets Manager coordinate, which storage's SecretsManagerSecretSource adapter needs (human message 2: "only if actually needed"). project/** only.
  FILES CREATED: none
  FILES MODIFIED:
    - project/Dependencies.scala
  COMMANDS RUN:
    - sbt -batch storage/update storage/compile: exit 0.
    - sbt -batch "show storage/Compile/dependencyClasspath": exit 0.
    - sbt -batch check: exit 0 on the tree at that point.
    - git diff --stat (read-only).
  TEST RESULTS (LOCAL/FIXTURE):
    - The build-engineer run was mid-phase: 1,855 tests, 0 failed.
    - The final orchestrator-run `sbt -batch check` exited 0 with 2,052 tests.
  VALIDATION RESULTS (LOCAL/FIXTURE):
    - checkModuleBoundaries passed ("9 projects, all edges allowed").
    - checkServicesRuntimeClasspath passed.
    - checkVersionLedger passed.
  ASSUMPTIONS: none
  RISKS: Secrets Manager is on the runtime classpath of storage and, transitively, of rag and services. rag and services reach it only through storage's adapters, and checkModuleBoundaries enforces that.
  MANUAL ACTION REQUIRED: none
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: human commit.

  --- Change ---
  - `val awsSecretsManager: ModuleID = awsSdk("secretsmanager")`, added to `awsSdkStorage`, with a comment that it is declared on storage only.
  - It uses the existing `Versions.awsSdkV2`, so project/Versions.scala is unchanged.
  - dependency-updater had no work and made no change.
  - No other new dependency was added in Phase 9.
