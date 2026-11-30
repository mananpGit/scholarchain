STATUS: COMPLETE
  OWNER: test-engineer
  WORK ORDER: Phase 17 final test run. Run `sbt check` once from the repository root, offline, with no edits, and report exactly what passed and failed. HEAD was given as 1782097130f48f2e62c8cb276963dd446c3c1564;
  I could not re-verify it because the fence refused `git rev-parse`.
  FILES CREATED: none in the repository. The scratch log is /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/0e7f31fc-b86f-4be1-ad69-0a2918bb0b1e/scratchpad/check.log (2470 lines). Note: the alias's
  own `markTestRun` step wrote `.claude/.last-test-run` ("markTestRun: all tests passed; wrote .last-test-run"). That write is part of `check`, not an edit by me.
  FILES MODIFIED: none
  COMMANDS RUN: `sbt -Dsbt.color=false -Dsbt.supershell=false check > <scratchpad>/check.log 2>&1` -> exit 0. After that, only read-only grep/sed over build.sbt and the log. The fence refused `git -C ... rev-parse
  HEAD`, and the guard refused `printenv` of the gate variables. Neither ran.
  TEST RESULTS: all Test-configuration suites passed. sbt printed 8 per-project summary lines, all with Failed 0 and Errors 0 (verbatim below). munit reported 158 suites, each "0 failed, 0 ignored". No `==> X`,
  `==> i` or `==> s` markers, and no `[error]` lines.
  VALIDATION RESULTS: every pre-test gate step printed `[success]`: boundaries, version ledger, It-gate self-test, image pins, docker-plan self-test, runtime isolation, services classpath, and the scalafmt checks.
  ASSUMPTIONS: The opt-in gates were closed. That comes from sbt's own lines "storage/It: SCHOLARCHAIN_STORAGE_IT is not 1; skipping all AWS integration suites" and "tests/It: SCHOLARCHAIN_TESTS_AWS_IT is not 1;
  ...", not from reading the environment.
  RISKS: sbt's summary lines do not name the project, so I cannot tie each line to a module. sbt printed no grand total. The It and DockerTest suites were compiled and format-checked but not run, so AWS and
  DynamoDB Local behaviour is not covered by this run.
  MANUAL ACTION REQUIRED: none
  BLOCKED-ON OWNER: N/A
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: orchestrator / human review of this report. `sbt check` passed on the final tree (untracked Markdown only).

  1. Task and scope
  A report-only run of `sbt check`. Nothing was declined and nothing was fixed or skipped. No orchestrator instruction to skip anything was received or used.

  2. Changes
  None under `tests/` or anywhere else.

  3. Results
  - What `check` expands to (build.sbt line 561 is `addCommandAlias("check", checkSteps.mkString("; ", "; ", ""))`; `checkSteps` is at lines 537-558):
    `checkModuleBoundaries; checkVersionLedgerSelfTest; checkVersionLedger; checkItGateSelfTest; checkImagePins; checkDockerPlanSelfTest; checkRuntimeIsolationSelfTest; checkRuntimeIsolation;
  checkServicesRuntimeClasspath; scalafmtSbtCheck; scalafmtCheckAll; It/scalafmtCheck; storage/DockerTest/scalafmtCheck; Test/compile; It/compile; storage/DockerTest/compile; markTestRun`
    - Formatting verification: scalafmtSbtCheck, scalafmtCheckAll, It/scalafmtCheck, storage/DockerTest/scalafmtCheck.
    - Compile: Test/compile, It/compile, storage/DockerTest/compile.
    - Tests run: only the Test configuration, through markTestRun. The build.sbt comment says: "Runs all Test-configuration suites (unit and contract tests that do not need AWS), then stamps .claude/.last-test-run
  only if they pass."
  - Gate-step output (verbatim, all `[success]`):
    - "checkModuleBoundaries: 9 projects, all edges allowed"
    - "checkVersionLedgerSelfTest: scanner expectations hold"
    - "checkVersionLedger: mirrors match project/Versions.scala; 446 build/source files free of version literals"
    - "checkItGateSelfTest: predicate and forwarding hold; closed It gates filter all suites"
    - "checkImagePins: javaRuntimeImage, dynamodbLocalImage, ryukImage pinned as <repo>:<tag>@sha256:<digest>"
    - "checkDockerPlanSelfTest: ..."
    - "checkRuntimeIsolationSelfTest: every planted reference is caught"
    - "checkRuntimeIsolation: 108 rag/services source file(s) free of scholarchain.storage.loader and org.duckdb references"
    - "checkServicesRuntimeClasspath: self-test passed; ..."
    - scalafmt "Checking 8 Scala sources" and "Checking 2 Scala sources"
  - Per-project test summaries, verbatim and in printed order (sbt does not label which project each line belongs to):
    [info] Passed: Total 428, Failed 0, Errors 0, Passed 428
    [info] Passed: Total 153, Failed 0, Errors 0, Passed 153
    [info] Passed: Total 361, Failed 0, Errors 0, Passed 361
    [info] Passed: Total 640, Failed 0, Errors 0, Passed 640
    [info] Passed: Total 465, Failed 0, Errors 0, Passed 465
    [info] Passed: Total 239, Failed 0, Errors 0, Passed 239
    [info] Passed: Total 137, Failed 0, Errors 0, Passed 137
    [info] Passed: Total 71, Failed 0, Errors 0, Passed 71
    - Ignored/skipped: not printed in sbt's summary lines. Every munit suite line reads "0 ignored".
    - Canceled: not printed.
    - Suites per project: not printed by sbt. From grepping munit "finished" lines by package, I count 158 suite lines: core 22, er 11, hadoop 11, rag 31, services 15, spark 12, storage 39, tests 17. This is my
  grep tally, not an sbt number.
    - Grand total: not printed by sbt.
  - Failing tests: none, so no owner routing is needed.

  4. Evidence
  - Command: `sbt -Dsbt.color=false -Dsbt.supershell=false check`, run from /Users/mananpatel/CS441/scholarchain. Exit code 0.
  - Wall time: I did not capture a precise start time. The first step completed at 07:41:06 local and the run ended at 07:53:33 local (2026-11-30T13:53:33Z), so about 12.5 minutes. sbt reported "Total time: 741 s
  (0:12:21.0)" for the final step (markTestRun).
  - Environment: sbt 1.12.15, Eclipse Adoptium Java 17.0.20.
  - Output tail:
    [info] markTestRun: all tests passed; wrote .last-test-run
    [success] Total time: 741 s (0:12:21.0), completed Nov 30, 2026, 7:53:33 AM
  - Log noise that does not mean failure: about 15 lines with WARN or Exception. They are `services.app.JobExecutor` "job ... failed with InterruptedException/IllegalStateException/RuntimeException",
  `services.http.JdkHttpServer` "exchange failed with RuntimeException", and dblp reader rejections (UTF-16 encoding, NUL byte, UnsupportedCharsetException NO-SUCH-CHARSET) from `tests` NewSurfaceProbesSuite
  scratch inputs. All of their suites reported 0 failed, so these look like expected negative-path logging. No `[warn]` or `[error]` lines from sbt.
  - Opt-in suites excluded, per the build.sbt comments:
    - "Opt-in suites (none runs in `check`; a human runs them)"
    - "Tests that do belong under src/it (configuration It), which `check` compiles and format-checks but does not run."
    - "Opt-in suites are compiled (so they cannot rot) but never run here."
    - The excluded suites are storage/It/test (SCHOLARCHAIN_STORAGE_IT=1), tests/It/test (SCHOLARCHAIN_TESTS_AWS_IT=1), and storage/DockerTest/test (DynamoDB Local via Testcontainers; "Suites skip themselves when
  no Docker daemon is reachable").
  - Redaction: no account IDs, bucket names or AWS hostnames appeared (no "amazonaws" in the log). The only paths in the output are local `tests/target/test-scratch` paths.

  5. Gate result
  - Failed: 0. Errors: 0.
  - Passed: the eight per-project values above, as printed. No grand total was printed.
  - Skipped/ignored: 0 per munit suite lines. The It and DockerTest configurations were not run, by design.

  6. Suspected owners for failures
  None, because there were no failures.