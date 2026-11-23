STATUS: COMPLETE.
  - LOCAL/FIXTURE: all services fixes are in place; the services gate passes; the final `sbt check` exits 0 with 2,487 tests.
  - REAL-AWS (human-run): read-only suite A0-A4 passed 5/5; storage suite A5 had 3 passed and 1 skipped. The services runtime has not been deployed or exercised against AWS.
  OWNER: service-engineer
  WORK ORDER:
    - Cycle 1:
      - gap 24 (2 tests), including the evidence path (K-24b)
      - the Armenian title (services side)
      - gap 25 (2 tests), including the SnapshotLoader.fromLocal manifest read
      - CR-03
      - CR-05
    - Cycle 2:
      - NEW-01 (services side)
      - NEW-02 (document it as the accepted LOCAL-only limit)
  FILES CREATED:
    - modules/services/src/test/scala/scholarchain/services/app/AdversarialRepairSuite.scala (cycle 1)
    - modules/services/src/test/scala/scholarchain/services/app/TitleScriptScreenSuite.scala (4 tests, cycle 2)
  FILES MODIFIED:
    - modules/services/src/main/scala/scholarchain/services/app/DisplayPolicy.scala (cycles 1 and 2)
    - modules/services/src/main/scala/scholarchain/services/app/GraphService.scala (cycle 2)
    - modules/services/src/main/scala/scholarchain/services/app/Health.scala
    - modules/services/src/main/scala/scholarchain/services/api/ApiError.scala
    - modules/services/src/main/scala/scholarchain/services/http/Http.scala
    - modules/services/src/main/scala/scholarchain/services/http/Router.scala
    - modules/services/src/main/scala/scholarchain/services/http/JdkHttpServer.scala
    - modules/services/src/main/scala/scholarchain/services/runtime/LocalObjectStore.scala
    - modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala
    - modules/services/src/test/scala/scholarchain/services/AuthAndHealthSuite.scala (readiness test replaced for CR-03)
    - modules/services/src/test/resources/examples/readyz.json
    - modules/services/README.md (cycle 2, "Known limitations")
  COMMANDS RUN:
    - Cycle 1:
      - Baseline `sbt -Dsbt.server.autostart=false -batch "services/test" "tests/testOnly scholarchain.tests.services.ServicesAdversarialSuite"`: exit 1 (services 118 passed; adversarial 3 failed).
      - `"services/scalafmtAll" "services/test" ...`: exit 0.
      - Final `"services/scalafmtCheckAll" "services/test" "tests/testOnly ...ServicesAdversarialSuite"`: exit 0.
    - Cycle 2:
      - Gate `sbt -Dsbt.server.autostart=false -batch "services/scalafmtCheckAll" checkVersionLedger "services/test" "tests/testOnly scholarchain.tests.services.ServicesAdversarialSuite"`: exit 1 (formatting).
      - `"services/Test/scalafmtOnly ..."`: exit 0.
      - The gate: exit 0.
      - Negative check with the screen turned off: exit 1.
      - Old-call variant: exit 0.
      - The final gate on the restored tree: exit 0.
  TEST RESULTS:
    - Module gate: services/test 137/137, Failed 0. This is 118 → 133 in cycle 1 → 137 in cycle 2. ServicesAdversarialSuite 24/24.
    - Final `sbt -Dsbt.server.autostart=false -batch check` (run by test-engineer): exit 0, 2,487 tests (LOCAL/FIXTURE).
  VALIDATION RESULTS:
    - services/scalafmtCheckAll passed.
    - checkVersionLedger passed ("445 build/source files free of version literals").
    - Negative check in cycle 2: with DisplayPolicy.title made to always show the title, TitleScriptScreenSuite failed 4 of 4. It was restored afterwards.
  ASSUMPTIONS:
    - sourceIdentifier has the form `source:key`.
    - A null, empty or `none` ORCID counts as absent.
    - Only the breakers reflect downstream dependencies, so only they became advisory. api-key, workflow, query-audit and snapshot stay critical.
    - The only stored-title field in rag evidence is `title`.
    - Deployed runs do not use LocalObjectStore.
  RISKS:
    - SECURITY AND OPERATIONS: the readiness semantics changed (CR-03). The human approved it.
    - The AuthAndHealthSuite readiness test was replaced to match CR-03. The code-reviewer judged it a legitimate contract change, not a weakened test.
    - The gap-25 residuals are documented as NEW-02 (accepted):
      - an intermediate-directory swap;
      - hard links;
      - a FIFO swapped in for the file.
    - SnapshotLoader.fromLocal now refuses a manifest whose final path component is a symlink.
    - The cycle-2 API tests do not tell looksLikeUnsafeTitle apart from the old looksLikeInstruction call, because rag changed both.
  MANUAL ACTION REQUIRED: human review of the modules/services diff, then commit. The untracked test files must be staged.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: the Phase 14 AWS window: runbook section B (B3 API auth and malformed input, B4 CloudWatch log redaction, B5 readiness and config omission), Neptune-backed graph routes, and live model calls.
  NEXT GATE: human commit. infra-engineer picks the Phase 12 health-check path knowing the CR-03 contract.

1. Task and scope
- In scope: gap 24, K-24b, the Armenian title, gap 25, CR-03, CR-05, NEW-01 (services side) and NEW-02 (doc).
- Only modules/services was edited. rag's ResearcherResolver screens and UntrustedText.looksLikeUnsafeTitle were reused unchanged.
- Declined: nothing.

2. Changes (each path under modules/services/)
- **app/DisplayPolicy.scala:**
  - candidate and evidenceItem re-screen sourceIdentifier and orcid. An unsafe value becomes "withheld", and the statement becomes HiddenStatement.
  - Cycle 2: `title` is public and hides a title when looksLikeUnsafeTitle is true.
- **app/GraphService.scala:** Neighbor.toJson uses DisplayPolicy.title. No looksLikeInstruction call is left in services main.
- **app/Health.scala:** breakers are advisory. /readyz returns 200 "degraded" with a `degraded` list, and 503 only on a critical failure.
- **api/ApiError.scala:** new error code INVALID_QUERY.
- **http/Http.scala, http/Router.scala, http/JdkHttpServer.scala:** malformed percent-encoding is kept and refused with 400 INVALID_CURSOR or INVALID_QUERY. Values are never echoed.
- **runtime/LocalObjectStore.scala:** no-follow attributes and a no-follow open, a real-path check of the parent before and after the open, and a bounded read of the opened channel.
- **runtime/ServicesRuntime.scala:** SnapshotLoader.fromLocal reads the manifest with readBounded.
- **README.md:** a "Known limitations" section (NEW-02).
- **AuthAndHealthSuite.scala:** readiness test replaced (CR-03).
- **readyz.json:** gained `"degraded": []`.
- **AdversarialRepairSuite.scala:** gap 24 candidate and evidence cases, CR-03, CR-05 and the manifest symlink.
- **TitleScriptScreenSuite.scala:** hiding on /v1/query, /v1/evidence and graph neighbours.

3. API delta (additive only)
- GET /readyz:
  - an open breaker gives 200 with `status: "degraded"` and a new top-level `degraded` array;
  - a critical failure still gives 503 `not-ready`.
- New error code 400 INVALID_QUERY. 400 INVALID_CURSOR is also used for a malformed cursor encoding.
- Unsafe sourceIdentifier and orcid values are shown as "withheld". Unsafe titles are shown as "[title not shown]".
- No routes or fields were removed. Clients that read `status == "ready"` will see the new value "degraded".

4. Evidence: see COMMANDS RUN. Final gates: cycle 1 exit 0 (services 133), cycle 2 exit 0 (services 137). The final `sbt check` exit 0 is in check-cycle2.log in the scratchpad.

5. Gate result: PASS.

6. Security flags, risks and escalations
- CR-03 changes the readiness contract. It is security- and operations-relevant, and the human approved it.
- NEW-02 is accepted as a documented LOCAL-only limit.
- Code-reviewer verdict on the services changes: resolved (review 2 for cycle 1, review 3 for cycle 2). Final APPROVE.
