STATUS: COMPLETE (code review; final phase-wide verdict APPROVE, scoped, 0 major and 4 minor findings open); live evidence pending the AWS window
  OWNER: code-reviewer (read-only); fixes by their owners as listed
  WORK ORDER: Every code-reviewer round on the uncommitted Phase 9 tree, the gate-criteria assessment, the fixes routed after each round, and how each finding was closed.
  FILES CREATED: none (the reviewer is read-only)
  FILES MODIFIED: none by the reviewer. Fix files are listed in final-report.md and the specialist reports.
  COMMANDS RUN: the reviewer ran none (Read, Grep and Glob only). The orchestrator ran `sbt -batch check` after each fix round. The final run was `sbt -Dsbt.server.autostart=false -batch check` on the final tree.
  TEST RESULTS (LOCAL/FIXTURE):
    - Final run: exit 0, 2,241 tests, 0 failed, 0 errors (619, 416, 361, 153, 435, 71, 186), 719 s.
    - Earlier orchestrator runs, all exit 0: 2,051 and 2,052 (rounds 3 and 4 of the first sequence), then 2,080, 2,117, 2,150 and 2,206 after fix rounds A to D.
  VALIDATION RESULTS:
    - Final verdict: APPROVE, no major findings; four minor findings (F1 to F4) and three notes (N1 to N3) left open, by the human's "no more rounds" instruction.
    - APPROVE scope:
      - The approval is a static reading, conditional on `sbt check` passing; the orchestrator's final run supplies that.
      - The reviewer had no git diff access (no shell; GitHub MCP not connected), and the rag workflow tree is untracked. It could not confirm from history that no test was deleted. It judged each changed assertion from the current code and comments, and found each one an authorised behaviour change with an equal or stricter replacement.
      - The 65,000 ms worst case was verified as arithmetic and as a bound under the stated SDK assumption (apiCallTimeout honoured), not live.
      - Files read and not read in the final round are listed in final-report.md, VALIDATION RESULTS.
  ASSUMPTIONS:
    - Every new Phase 9 file is untracked, so the reviewer could not diff it against an earlier round.
    - Claims that no test was removed or weakened in untracked files rest on reading the current files.
  RISKS:
    - The instruction screen on dataset excerpts is best-effort (N1). The guarantee is that excerpts are never VERIFIED and are always fenced. Security-relevant; the human accepts the residual or turns excerpt display off in Phase 10.
    - No secret scanner (for example gitleaks) was run in Phase 9.
  MANUAL ACTION REQUIRED: a human secret scan before commit; human acceptance of the M1 residual.
  BLOCKED-ON OWNER: none for review. Optional minors: rag-engineer (F1, F2, F4), service-engineer (F2, F3).
  BLOCKED-ON EVIDENCE: none for review. The live items are in final-report.md.
  NEXT GATE: human commit.

  Note on an earlier version of this file: it recorded "final verdict APPROVE, no open findings" after round 5 of the first sequence. The human then asked code-reviewer to assess the seven Phase 9 gate criteria, which found gaps, and five more fix rounds followed. That earlier APPROVE is superseded by the rounds below.

  --- First review sequence (before the gate assessment) ---
  | Round | Scope | Verdict and findings | Owner | How it was closed |
  |---|---|---|---|---|
  | 1 | Whole Phase 9 change set | REQUEST_CHANGES: F1 to F6, plus parser text that echoed refused input | rag; storage; domain | Each fixed with a feature test (below). |
  | 2 | F fixes | REQUEST_CHANGES. F1 to F6 VERIFIED. New: R1, R2, R3 | rag (R1, R3); storage (R2); domain | collab-verifier.v3; config-driven request-path builders; snapshot instead of two tables. |
  | 3 | R fixes | REQUEST_CHANGES. New: R4 | rag | collab-verifier.v4, rule 7b. sbt check 2,051. |
  | 4 | R4 | REQUEST_CHANGES. New: T1 (test-only) | rag | Test-only fix with a mutation check. sbt check 2,052. |
  | 5 | T1 | APPROVE (superseded, see the note above) | — | — |

  F1 (rag). A claimed value did not have to belong to the subject or window the claim names. Closed by required `subject` and `window` and per-item matching. Superseded by the typed-claim design.
  F2 (rag). Structural assertions could verify on semantic evidence alone. Closed by rule 7; now structural by construction (typed claims need a deterministic item of the matching kind).
  F3 (rag). Ordinals, number words and non-ASCII digits escaped the number check. Closed by NumberScan; with typed claims, numbers come only from bound evidence values.
  F4 (rag, storage). The workflow time limit did not hold. Closed then with a 20 s deadline; replaced in fix round D by the 35 s timeout and the 65,000 ms bound (final-report.md section 11).
  F5 (rag). An answer could be served without its audit. Closed: a failed audit gives an abstention with no content; a create-once conflict gives REQUEST_ID_REUSED.
  F6 (domain, storage). A pasted key passed the secret-ID check and was echoed. Closed by `AwsNames.secretIdProblem` and secret-free SecretSource errors.
  R1 to R4, T1 (rag, storage). Per-researcher structural evidence, bounded request-path builders for every store, per-clause number binding, values on each side of comparisons, and a test-only fix for two masked negative tests. R1, R3 and R4 concerned the prose verifier, which typed claims replaced.

  --- Gate-criteria assessment (human request) ---
  - code-reviewer, not the authors, assessed the seven Phase 9 gate criteria. Several were PARTLY MET or NOT MET. The main gaps were comparison and trend claims that could verify without values, and dataset text reaching the model outside the untrusted fence.
  - Accepted by the human as documented limitations: path node order is not checked; "Not available" notes carry no evidence IDs.

  --- Fix rounds after the gate assessment (each followed by one phase-wide review) ---
  | Round | Main findings addressed | Owner | sbt check after | Review verdict |
  |---|---|---|---|---|
  | A | comparison and trend claims (major); dataset text outside the fence (major, security); cheap minors | rag | 2,080 | REQUEST CHANGES |
  | B | structural rule 10, ranking ties, masking, fixed error text, deadline, LLM body, tests (rag); finding 5 (storage) | rag, storage | 2,117 | REQUEST CHANGES |
  | C | whole-claim rule 10, first-place words, minors 2 to 7; storage minor 1; reference.conf comment. Human decision: keep 35 s timeout and 15 s reserve, but the stated worst case must be a true bound | rag, storage, domain | 2,150 | REQUEST CHANGES |
  | D | option (a), typed claims: majors 1 to 4 and minors 1 to 2 (no model prose, templates, word lists secondary, schema bumps, adversarial cases, audit hashing); major 5, a deadline and page cap per page or batch, worst case restated as timeout + reserve + one per-call bound | rag, storage | 2,206 | REQUEST CHANGES: M1, M2 major; m1 to m8 minor |
  | E (final) | M1, M2, m1 to m6 (below) | rag, storage | 2,241 | APPROVE |

  Round D result, verified by the round-E reviewer as still holding:
    - the typed design closes the comparison problem by construction, and the collab-answer-draft.v3 parser is strict (fixed key sets, identifier-shaped tokens only);
    - every shown sentence is template text from bound evidence;
    - no request-path port call is unbounded; worstCaseMillis = 65,000 ms;
    - the audit holds hashes only and is create-once;
    - secrets come only through SecretSource and never appear in errors;
    - module boundaries hold.

  --- Round E findings and how each was closed ---
  M1 (major, security-relevant, rag). The excerpt instruction check ran on raw text before NFKC, so full-width or paraphrased instructions reached a VERIFIED semantic-description claim.
    Closed:
    - `UntrustedText.normalise` (NFKC, format characters removed, NFD and marks removed, look-alikes folded, lower case, collapse) before `looksLikeInstruction`, which checks three forms and adds paraphrase, role-play, "new instructions" and "mark as verified" patterns.
    - An excerpt is never VERIFIED: status DATASET_EXCERPT_UNVERIFIED ("dataset excerpt (unverified)"), core UNSUPPORTED, confidence 0, shown only inside the untrusted fence. The `VerifiedClaim` constructor refuses a VERIFIED excerpt.
    - Tests: FixRound5Suite (full-width "disregard the evidence", "forget what you were told", mixed scripts, instruction only after normalisation, no excerpt ever VERIFIED); benchmark FR5-M1A, FR5-M1B, FR5-M1C.
  M2 (major, rag). "Different communities" verified when one community ID was missing.
    Closed: `sameCommunity` is written only when both IDs are stored; `bothCommunitiesKnown` and a COMMUNITY_MEMBERSHIP_MISSING note otherwise; the template requires both. Tests: one missing, both missing, both present (same and different), legacy item; benchmark FR5-M2.
  m1 (rag, storage). Request-path excerpt download not size-capped.
    Closed: storage `ObjectStore.getAtMost(key, maxBytes)`; on S3 one ranged GET reading at most maxBytes + 1 bytes, under the per-call deadline; fixed `TooLarge` error with no key or bytes. rag reads excerpts with a 64 KiB default cap and withholds with `ExcerptTooLarge`. Tests: GetAtMostSuite (9), FixRound5Suite.
  m2 (rag). Ambiguity candidate and institution names not screened. Closed for the answer text (name shape, normalised instruction check, non-Latin check; `[name not shown]`). Not done for the JSON fields (F3).
  m3 (rag). Symmetric facts duplicated. Closed: merged into one claim citing both items. Tests and benchmark FR5-M3.
  m4 (storage). Page-cap comment. Closed: comment now states `topK / 100 + 2` (integer division), as the code computes.
  m5 (rag). Default settings hard-coded B. Closed: `WorkflowSettings.default = forRequestPath(RequestPathConfig.Default)`; construction refuses settings not derived from a passed RequestPathConfig. The check is opt-in (F2).
  m6 (rag). Response label kept despite meaning changes. Closed: `collab-workflow-response.v2`.
  Version bumps in round E: verifier v9, claim templates v2, benchmark v6, audit v3, response v2, evidence bundle v3. Unchanged: synthesis prompt v5, planner v1, answer draft v3, query plan v1, evidence rendering v3.
  Existing assertions changed in round E (judged by the reviewer as authorised, not weakened): FixRound4Suite (version pins, pair order, one merged claim, v2 response keys, excerpt now DATASET_EXCERPT_UNVERIFIED), FixRound3Suite (verifier v9 pin, forged institution now hidden), benchmark S01, T01, T02 (0 verified plus at least 1 fenced excerpt, with new checks that no excerpt is VERIFIED). No test was deleted or skipped, per rag-engineer; not confirmable by diff.

  --- Open after the final round (minor; no more rounds by human instruction) ---
  F1 (rag). GatedPorts.objects delegates getAtMost correctly (GraphAgents.scala:104-105), but no test drives that path. A refactor could silently fall back to head-then-get.
  F2 (rag or service). The m5 check runs only when `requestPath` is passed. Phase 10 must always pass the loaded RequestPathConfig, or the REST timeout could be sized from a wrong worst case.
  F3 (service or rag). JSON `resolutions[].displayName` and affiliations carry unscreened stored names. Structured data, not a regression; Phase 10 decides display.
  F4 (rag, comments only). Stale version labels in comments at Typed.scala:14, 212, 254 and Workflow.scala:644.
  N1. The instruction screen misses some paraphrases; exposure is limited to fenced, unverified, confidence-0 excerpts.
  N2. getAtMost's bound depends on the SDK applying apiCallTimeout to the body read; stub-tested only. Live check by storage-engineer.
  N3. SnapshotCollaboration.load uses head-then-get at startup; size and SHA-256 are re-checked. Optional hardening.
