STATUS: COMPLETE (offline, LOCAL/FIXTURE). Two human-run REAL-AWS results are recorded: the read-only suite A0-A4 passed 5/5 and the storage suite A5 had 3 passed and 1 skipped. The rest of the live evidence is BLOCKED-ON the Phase 14 AWS window.
  OWNER: orchestrator (main session)
  WORK ORDER: Phase 11, adversarial testing and repair.
    - The orchestrator routed the work to the owning agents in this order:
      1. test-engineer: adversarial and cross-module tests, and the AWS runbook.
      2. code-reviewer: adversarial review of the repository and the diff.
      3. Repair cycle 1: rag-engineer, service-engineer, storage-engineer and test-engineer, followed by a code-reviewer reread.
      4. Repair cycle 2: rag-engineer, service-engineer, build-engineer and test-engineer, followed by a code-reviewer reread.
    - The human pre-approved both repair cycles.
    - The orchestrator authored no repository artifact. These reports were drafted in the session scratchpad at the human's request.
  FILES CREATED: none in the repository (the orchestrator has no write territory). Scratchpad only: the phase reports. See final-report.md for the full list of changed files.
  FILES MODIFIED: none in the repository.
  COMMANDS RUN:
    - Read-only inspection, all exit 0:
      - git status --porcelain --untracked-files=all and git diff --stat;
      - find -newer against the final check log, for the freeze check;
      - grep and sed over the session transcript, to extract the agents' reports;
      - reading the agents' sbt logs in the scratchpad.
    - Refused by the agent fence and not retried in that form:
      - a heredoc with python3;
      - mkdir in the scratchpad;
      - running a python3 helper script.
      The extraction was redone with grep and sed.
    - One find over the whole repo timed out and was moved to the background. I stopped it and narrowed it to the changed paths.
    - The Stop hook runs `sbt check` by itself after source changes. Once it collided with an agent's sbt run (ServerAlreadyBootingException on the sbt boot lock). After that, agent sbt runs were made one at a time. The human told the orchestrator to ignore the cached failure from the hook while the intentional failures stood.
  TEST RESULTS: (LOCAL/FIXTURE, final tree) `sbt -Dsbt.server.autostart=false -batch check`, run by test-engineer, exit 0, 775 s, 0 failed, 0 errors, 0 ignored.
    core 640 | services 137 | entity-resolution 153 | rag 458 | spark 71 | storage 428 | hadoop 361 | tests 239 | total 2,487
  VALIDATION RESULTS: every step of the `check` alias passed:
    - scalafmt
    - compile, including It/compile
    - checkModuleBoundaries
    - checkVersionLedger
    - checkImagePins
    - checkRuntimeIsolation
    - checkServicesRuntimeClasspath
    - checkItGateSelfTest
    - tests
    Final code review: APPROVE.
    Freeze check: no source, build or test file changed after the final APPROVE (see the end of this report).
  ASSUMPTIONS:
    - sbt prints module totals without project names. They were matched to modules by summing each module's per-suite lines, and each sum equals one sbt total line.
    - The REAL-AWS results and the human decisions below are recorded as the human gave them. The orchestrator did not re-derive them.
  RISKS:
    - Two low findings stay open as follow-ups: NEW-06 (rag-engineer) and NEW-07 (build-engineer, test-engineer).
    - Security- and operations-relevant changes, which the human reviews before merge:
      - CR-03, the readiness semantics (approved by the human);
      - the identifier and title screens;
      - the AWS test gates.
  MANUAL ACTION REQUIRED: the human saves these reports, runs a secret scan, reviews the diff and commits. The untracked files must be staged.
  BLOCKED-ON OWNER: rag-engineer (NEW-06, optional). build-engineer and test-engineer (NEW-07, optional). infra-engineer (a proper read-only AWS role, Phase 12).
  BLOCKED-ON EVIDENCE: the Phase 14 AWS window: runbook section B (B1 to B6), Neptune, and live model calls (Anthropic, Voyage).
  NEXT GATE: human commit.

Reports in this set (scratchpad):
1. agent-report.md (this file, orchestrator)
2. test-engineer-report.md
3. code-reviewer-report.md
4. rag-engineer-report.md
5. service-engineer-report.md
6. storage-engineer-report.md
7. build-engineer-report.md
Plus final-report.md, the phase result.

Routing log:
1. test-engineer (initial run).
   - Wrote the adversarial tests for requirements 1 to 21 and gaps 22 to 25: +48 Test-scope tests, plus ReadOnlyAwsSuite (It).
   - Wrote the AWS runbook to the scratchpad.
   - `sbt check` exit 1: 2,422 of 2,434 passed, with 12 intentional failures (7 owned by rag-engineer, 5 by service-engineer).
   - The human said the failures stay failing until repaired, and that the cached Stop-hook failure should be ignored.
2. The human ran runbook section A against live AWS and supplied a REAL-AWS evidence summary.
   - The first run of A1 to A4 passed 4/4. Its profile was not recorded.
   - A5 had 3 passed and 1 skipped.
3. code-reviewer, review 1: REQUEST_CHANGES.
   - Findings: CR-01 high; CR-02, CR-03 and CR-04 medium; CR-05, CR-06 and CR-07 low.
   - Refinements of two known items: K-24b (the gap-24 evidence path) and K-GATE (the AWS gate).
4. Repair cycle 1, routed by owner:
   - rag-engineer: gap 22, gap 23, req 11, the Armenian look-alikes, and gap 24 at the resolver. Gate exit 0, rag 447.
     - It was resumed once to fix a checkVersionLedger hit in its new test by building the string from parts. That then needed a scalafmt fix.
   - service-engineer: gap 24 (candidate and evidence, K-24b), gap 25, CR-03 and CR-05. Gate exit 0, services 133.
   - storage-engineer: CR-01 and CR-02. Gate exit 0, storage 428.
   - test-engineer: CR-04, CR-07, the shared AWS guard (K-GATE, partial) and the runbook corrections.
     - `sbt check` exit 0, 2,472 tests.
   - code-reviewer, reread 1: REQUEST_CHANGES.
     - Confirmed resolved: CR-01 to CR-05, CR-07 and all 12 known items, except the Armenian title (partial).
     - New findings: NEW-01 medium; NEW-02, NEW-03 and NEW-04 low; NEW-05 trivial.
     - CR-06 needs the human.
   - The orchestrator stopped and reported to the human.
5. Repair cycle 2. The human set the scope: NEW-01, NEW-03, NEW-04, NEW-05 and the build-level It gate. NEW-02 is accepted as a documented limit.
   - rag-engineer: NEW-01 (rag side), NEW-03 and NEW-05. Gate exit 0, rag 458.
   - service-engineer: NEW-01 (services side) and NEW-02 (README). Gate exit 0, services 137.
   - build-engineer: the build-level It gate and the self-test. `sbt check` exit 0.
   - test-engineer: NEW-04 and the runbook update.
     - Final `sbt check` exit 0, 2,487 tests.
   - code-reviewer, reread 2: APPROVE. New low findings: NEW-06 and NEW-07.
   - The orchestrator stopped and reported to the human.

Agents used:
- test-engineer: 3 runs.
- code-reviewer: 3 runs.
- rag-engineer: 2 cycles, plus one resumed follow-up in cycle 1.
- service-engineer: 2 runs.
- storage-engineer: 1 run.
- build-engineer: 1 run.

No agent wrote outside its territory. No agent made an AWS, Terraform, Anthropic or Voyage call. No agent ran `sbt clean`. Nothing was committed.

The human's REAL-AWS runs (recorded as given):
- ReadOnlyAwsSuite A0 to A4, rerun on the final code: 5/5 passed, 0 failed, 0 skipped (JUnit checked), under the Phase 8 loader role.
- Under the bounded-write integration role, A3 and A4 fail with AccessDenied, which is expected for that role. A1 to A4 need a read profile, not the A5 profile. A proper read-only role is a Phase 12 item.
- The first A1 to A4 run passed 4/4 and did not record its profile.
- Storage suite A5: 3 passed, 1 skipped.
- The earlier A5 run's 3 test vectors: a key-level check is not possible from the saved log, because the log predates key logging. The live ResearcherProfile count is 3,982, equal to the Phase 8 count.

The human's decisions (recorded as given):
- CR-03 approved. An open circuit breaker makes /readyz return 200 degraded. It returns 503 only when a critical check fails.
- NEW-02 accepted as a documented local-only limit.
- NEW-06 and NEW-07 stay open as follow-ups. They were not fixed in Phase 11.
- CR-06 resolved: the runbook was produced by test-engineer and run by the human.
- The repo copy of aws-integration-runbook.md has a corrected line 3 (status). The scratchpad copy does not.

Freeze check (read-only):
- Changed or untracked files, from git status and git diff --stat: 24 modified files (915 insertions, 147 deletions) and 19 untracked, 43 files in total.
  - 17 production code files.
  - 16 test files.
  - 2 build files.
  - 8 docs.
  The full list is in final-report.md under "Freeze check".
- Newer than the final sbt check log: only the 6 human-placed files under docs/agent-runs/phase-11/.
- Not newer than the log:
  - every changed production, test and build file;
  - the two module docs;
  - all core, hadoop, spark and entity-resolution sources;
  - the project/ build files and .scalafmt.conf.
- Result: frozen. Nothing outside docs/ changed after the final APPROVE. This rests on modification times and the git file list, not on hashing file contents.
