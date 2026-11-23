STATUS: COMPLETE.
  - LOCAL/FIXTURE: all rag fixes are in place; the rag gate passes; the final `sbt check` exits 0 with 2,487 tests.
  - REAL-AWS (human-run): read-only suite A0-A4 passed 5/5; storage suite A5 had 3 passed and 1 skipped. No rag code path calls a live model in either suite.
  OWNER: rag-engineer
  WORK ORDER:
    - Cycle 1:
      - gap 22 (2 tests)
      - gap 23 (4 tests)
      - req 11 (1 test)
      - the Armenian look-alikes (rag side of the 2/12 title)
      - gap 24 at the resolver (K-24b, rag side)
      - a follow-up: a checkVersionLedger hit in the new test
    - Cycle 2:
      - NEW-01 (rag side)
      - NEW-03
      - NEW-05
  FILES CREATED:
    - modules/rag/src/test/scala/scholarchain/rag/workflow/AdversarialRepairSuite.scala (12 tests, cycle 1)
    - modules/rag/src/test/scala/scholarchain/rag/workflow/RepairCycle2Suite.scala (11 tests, cycle 2)
  FILES MODIFIED:
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Verification.scala (cycle 1)
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala (cycles 1 and 2)
    - modules/rag/src/main/scala/scholarchain/rag/workflow/SemanticAgent.scala (cycles 1 and 2)
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Untrusted.scala (cycles 1 and 2)
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Resolver.scala (cycle 1)
    - modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala (cycle 2)
    - modules/rag/src/test/scala/scholarchain/rag/workflow/CollabWorld.scala (fixture, cycle 1)
  COMMANDS RUN:
    - Cycle 1:
      - `sbt -Dsbt.server.autostart=false -batch "rag/test" "tests/testOnly scholarchain.tests.rag.RagAdversarialSuite"`: exit 0.
      - `"rag/scalafmtCheckAll"`: exit 1 (2 files unformatted). Then `"rag/scalafmtAll" "rag/scalafmtCheckAll"`: exit 0.
      - The gate again: exit 0.
      - Informational: services/test plus ServicesAdversarialSuite: exit 1, with 3 failures outside rag.
      - Follow-up: `checkVersionLedger "rag/scalafmtCheckAll"`: exit 1 (line too long), then exit 0.
    - Cycle 2:
      - Gate `sbt -Dsbt.server.autostart=false -batch "rag/scalafmtCheckAll" checkVersionLedger "rag/test" "tests/testOnly scholarchain.tests.rag.RagAdversarialSuite"`: exit 1 (scalafmt).
      - `"rag/Test/scalafmt"`: exit 0.
      - The gate: exit 0.
      - A fail-without-change probe: exit 1, as expected.
      - The final gate after removing the probe: exit 0.
  TEST RESULTS:
    - Module gate: rag/test 458/458, Failed 0. This is 435 + 12 (cycle 1) + 11 (cycle 2). RagAdversarialSuite 16/16.
    - Final `sbt -Dsbt.server.autostart=false -batch check` (run by test-engineer): exit 0, 2,487 tests (LOCAL/FIXTURE).
  VALIDATION RESULTS:
    - rag/scalafmtCheckAll passed.
    - checkVersionLedger passed ("444 build/source files free of version literals").
    - Fail-without-change probe in cycle 2: the screen and the version partition were disabled, then RepairCycle2Suite was run. 7 of 11 failed: all the NEW-01 detection tests and all the NEW-03 stale tests. The 4 controls passed. The probe was removed afterwards and checked by grep.
  ASSUMPTIONS:
    - The expected query-time model version is the embedder's provider:modelId:dimension.
    - Safe source keys match a fixed ASCII pattern and pass looksLikeInstruction. A blank ORCID counts as absent.
    - A "word" is a maximal run of letters, with combining marks inside it. Text is NFKC-normalised and format characters are stripped first.
    - Only Latin mixed with another script is flagged.
  RISKS:
    - In cycle 1, "fails without the change" was shown by reasoning. In cycle 2 it was shown by the probe.
    - The CollabWorld fixture now tags vectors with the hashing embedder's version.
    - Over-refusal: words mixing Latin and another script, such as "GPU加速", are hidden. looksLikeInstruction flags them too (NEW-06, open).
    - A title written entirely in a look-alike script with no Latin letters is not caught by this rule, by design.
    - displayName, affiliations and coauthorContext in identityEvidence are copied unscreened. They were outside the work order.
  MANUAL ACTION REQUIRED: human review of the modules/rag diff, then commit.
  BLOCKED-ON OWNER: none. The services-side call sites for NEW-01 and gap 24 were routed to service-engineer and are done. NEW-06 is an open follow-up owned by rag-engineer.
  BLOCKED-ON EVIDENCE: the Phase 14 AWS window: live model calls (Anthropic, Voyage), runbook section B and Neptune.
  NEXT GATE: human commit.

1. Task and scope
- In scope: gap 22, gap 23, req 11, the Armenian look-alikes, gap 24 at the resolver, the version-ledger follow-up, NEW-01 (rag side), NEW-03 and NEW-05.
- Declined and routed to service-engineer:
  - the services display of gap 24;
  - DisplayPolicy.title and the graph-neighbour titles for the Armenian title and NEW-01;
  - the gap-25 LocalObjectStore tests.
- No edits were made under tests/.

2. Changes (each path under modules/rag/)
- **Verification.scala:** the NumberScan numeral regex reads a thousands-grouped numeral first and strips the commas. "1, 234" and "1,23" stay as separate numbers.
- **Typed.scala:**
  - New PathShape.wellFormed, which checks that the endpoints match, fromId ≠ toId, pathLength ≥ 1, there are pathLength + 1 nodes, and no node repeats.
  - TypedClaimVerifier makes a claim citing a malformed path UNSUPPORTED, and ClaimTemplates refuses to render it.
  - Cycle 2: doc comments reordered (NEW-05).
- **SemanticAgent.scala:**
  - New parameter expectedModelVersion (default None) and queryModelVersion. A stale-version hit is dropped before its text is read, with the fixed StaleModelVersion note, and the stored version is never echoed.
  - Cycle 2: confirmSubjectChecked and SubjectConfirmation(entityId, staleModelHits). confirmSubject delegates to it.
- **Untrusted.scala:**
  - Cycle 1: 14 Armenian Confusables entries.
  - Cycle 2: hasMixedScriptWord and looksLikeUnsafeTitle. looksLikeInstruction now also flags mixed-script words. There is no per-script list.
- **Resolver.scala:** IdentifierWithheld ("withheld"), screenedSourceIdentifier and screenedOrcid (format and checksum through core Normalization). These are used by identityEvidence and Candidate.toJson.
- **Workflow.scala:** subjectFilter records the stale-hit count with the fixed note.
- **CollabWorld.scala (fixture):** vectors carry the fixture embedder's version, built from parts.
- **AdversarialRepairSuite.scala (12 tests):**
  - gap 22: grouped numerals and their controls;
  - gap 23: the control, plus reversed, mid-list, wrong-count and repeated-node paths;
  - req 11: the control, stale exclusion, and a configured mismatch;
  - Armenian: normalisation and instruction detection;
  - gap 24: hostile and markup identifiers, ORCID checksums, and a clean control.
- **RepairCycle2Suite.scala (11 tests):**
  - flagged: Coptic U+2C9F, Cherokee, Komi Cyrillic, zero-width splits and mathematical letters;
  - still shown: single-script Greek, Han, Cyrillic, accented and decomposed Latin, and scripts mixed only across words;
  - NEW-03: stale-hit confirmation.

3. Evaluation
- Dataset version: the CollabWorld fixture (LOCAL/FIXTURE).
- Retrieval metrics (recall@k, MRR, nDCG) and groundedness were NOT RUN in either cycle, because prompts and retrieval ranking did not change.
- The changes only make the checks stricter:
  - malformed paths become UNSUPPORTED;
  - stale-model hits are excluded;
  - unsafe identifiers are withheld;
  - mixed-script titles are hidden.
- Failure examples by ID:
  - gap 22: "1,234" and "12,345,678".
  - gap 23: reversed, mid-list, wrong-count and repeated-node paths.
  - req 11: a stale-version hit at distance 0.
  - 2/12: an Armenian U+0585 title.
  - NEW-01: a Coptic U+2C9F title.
  - NEW-03: a stale summary hit confirming a topic.

4. Evidence: see COMMANDS RUN. Final gates: cycle 1 exit 0 (rag 447), cycle 2 exit 0 (rag 458). The final `sbt check` exit 0 is in check-cycle2.log in the scratchpad.

5. Gate result: PASS.

6. Risks and escalations
- NEW-06 (low, open): misleading "instruction-like" label and over-refusal for notation such as "NF-κB", "Aβ42" and "GPU加速". Suggested fix: a separate mixedScriptText flag, plus a test that documents the over-refusal.
- Code-reviewer verdict on the rag changes: resolved (review 2 for cycle 1, review 3 for cycle 2). Final APPROVE.
