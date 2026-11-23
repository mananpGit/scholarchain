STATUS: COMPLETE.
  - LOCAL/FIXTURE: the build-level It gate and its self-test are in place; `sbt check` exits 0 with 2,487 tests.
  - REAL-AWS (human-run): read-only suite A0-A4 passed 5/5; storage suite A5 had 3 passed and 1 skipped. Both ran through the gated It configs.
  OWNER: build-engineer
  WORK ORDER: (cycle 2)
    - K-GATE (the AWS-gate finding, low): add a build-level It gate for `tests / It` that copies storageItSettings and is keyed on SCHOLARCHAIN_TESTS_AWS_IT.
    - Forward the two storage It system properties to the forked JVM when they are set.
    - Keep `check` compiling It without running it.
    - Add a self-test.
  FILES CREATED:
    - project/ItGate.scala
  FILES MODIFIED:
    - build.sbt
  COMMANDS RUN: (from the repository root; neither gate variable was set)
    1. `sbt -Dsbt.server.autostart=false -batch "tests/It/compile" "storage/It/compile" checkModuleBoundaries checkVersionLedger checkItGateSelfTest checkVersionLedgerSelfTest scalafmtSbtCheck "It/scalafmtCheck"`: exit 0.
    2. `sbt -Dsbt.server.autostart=false -batch "tests/It/definedTestNames" "tests/It/testOnly *"`: exit 0.
    3. `sbt -Dsbt.server.autostart=false -batch "show storage/It/javaOptions"`: exit 0.
    4. `sbt -Dsbt.server.autostart=false -Dscholarchain.it.vectorIndex=probe-index -Dscholarchain.it.allowLiveIndexWrites=false -batch "show storage/It/javaOptions"`: exit 0.
    5. `sbt -Dsbt.server.autostart=false -batch check`: exit 0.
  TEST RESULTS:
    - Module gate: `sbt check`, exit 0. Per project: 640, 153, 428, 137, 458, 71, 361, 239. Failed 0, Errors 0. No It suite ran.
    - Final `sbt -Dsbt.server.autostart=false -batch check` (rerun by test-engineer on the final tree): exit 0, 2,487 tests (LOCAL/FIXTURE).
  VALIDATION RESULTS:
    - With the gate closed, `tests/It/testOnly *` logged:
      - "tests/It: SCHOLARCHAIN_TESTS_AWS_IT is not 1; skipping all AWS integration suites"
      - "Passed: Total 0"
      - "No tests to run"
      No suite was loaded.
    - Property forwarding:
      - with no -D flags, there are no scholarchain.it.* entries;
      - with the flags, both properties are forwarded.
    - checkItGateSelfTest passed.
    - checkModuleBoundaries passed ("9 projects, all edges allowed").
    - checkVersionLedger passed ("446 build/source files free of version literals").
    - The scalafmt checks passed.
  ASSUMPTIONS:
    - A forwarded property is passed whenever it is defined, unchanged.
    - The tests It config gets the filter only, with no -D enabled property, because AwsGuardedSuite reads the environment variable.
  RISKS:
    - JvmOptions.testBase appears twice in the It javaOptions. This was already the case before, and it is harmless.
    - The gate is read from the sbt JVM's environment when the task runs, so a long-lived sbt shell keeps the state it started with. NEW-07 (open, low) is the code-reviewer's follow-up on this.
  MANUAL ACTION REQUIRED: human review of build.sbt and project/ItGate.scala, then commit. project/ItGate.scala is untracked and must be staged.
  BLOCKED-ON OWNER: none. NEW-07 is an optional follow-up: fail loudly when an It test task is requested explicitly while the gate is closed.
  BLOCKED-ON EVIDENCE: the Phase 14 AWS window: runbook section B, Neptune, and live model calls. None of these depend on build changes.
  NEXT GATE: human commit.

1. Task and scope
- In scope: the build-level gate for tests/It, the storage It property forwarding, and a self-test.
- Not touched: project/Versions.scala, modules/** and tests/**.
- No AWS calls, no It run and no `sbt clean`.
- Declined: nothing.

2. Changes (each owned path, with its purpose)
- **project/ItGate.scala (new):**
  - `enabled(env, envVar)` is true only for the exact value "1".
  - `forwardedProperties` returns `-D<name>=<value>` for each property that is set.
  - `storageForwardedProperties` lists `scholarchain.it.vectorIndex` and `scholarchain.it.allowLiveIndexWrites`.
  - The gate variable names: SCHOLARCHAIN_STORAGE_IT and SCHOLARCHAIN_TESTS_AWS_IT.
  - `selfTest()`:
    - rejects "", "0", "true", " 1", "1 " and "01";
    - checks that one project's variable does not open the other's gate;
    - checks that forwarding passes only set properties, in order.
- **build.sbt:**
  - A generic `itGateSettings(label, envVar)` that adds `Tests.Filter(_ => false)` when the gate is closed.
  - storageItSettings now uses it, and passes the two properties through `It / javaOptions`.
  - A new `testsItSettings` for the `tests` project.
  - A new `checkItGateSelfTest` task in `checkSteps`, which also checks that a closed gate really filters a probe suite.
  - Header comments updated.
  - `check` still runs It/compile and not It/test.

3. Module graph (unchanged, matches CLAUDE.md)
- core is the leaf.
- hadoop, entity-resolution and storage depend on core.
- spark depends on core and entity-resolution.
- rag depends on core and storage.
- services depends on core, storage and rag.
- tests depends on every module, in Test scope only.
- checkModuleBoundaries passed.

4. Evidence: see COMMANDS RUN and VALIDATION RESULTS. Key output lines:
- "tests/It: SCHOLARCHAIN_TESTS_AWS_IT is not 1; skipping all AWS integration suites"
- "checkItGateSelfTest: predicate and forwarding hold; closed It gates filter all suites" (check-cycle2.log, line 15)

5. Gate result: `sbt check` PASS (exit 0).

6. Risks, follow-ups and escalations
- NEW-07 (low, open): a gated It run can pass with 0 suites.
- Optional: remove the duplicated testBase option (low priority).
- test-engineer still owns the in-suite guard. The build filter is a second layer, not a replacement.
- Code-reviewer verdict: K-GATE resolved (review 3). Final APPROVE.
