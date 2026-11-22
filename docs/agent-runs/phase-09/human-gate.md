# Phase 9 human gate

Decision: ACCEPTED

Accepted commit: hash recorded in commit.txt (this phase has one commit).

## Overview
Phase 9 is the runtime collaboration-analysis workflow: ten stages in modules/rag, with storage reads and
a create-once audit in modules/storage. All results are LOCAL/FIXTURE (in-memory fakes). Live proof is
deferred to the consolidated AWS phases. All seven gate criteria pass offline, none is unmet for an
offline phase, and the phase is accepted.

## Decisions and exceptions
- Claims are typed. The model picks only claim types, evidence IDs and values; claim text comes from
  versioned templates, never from model prose. This replaced a free-text verifier after repeated review
  rounds kept finding new phrasings.
- Dataset excerpts are untrusted. They appear only fenced and marked unverified. The instruction screen on
  them is best-effort (N1), accepted in writing here. Phase 10 hides excerpts by default.
- Audit-or-abstain: without the QueryAudit table, every live request returns AUDIT_UNAVAILABLE.
- Bridge questions return BRIDGE_METRIC_NOT_AVAILABLE, because the participation coefficient never
  reaches the metric stores. Loading it is deferred.
- Exact counts, paths, components and bridge metrics come from graph or metric stores, never from vector
  similarity.

## Fix Rounds
The code went through several review rounds: R1-R4 and T1, an independent gate review, and then phase-wide
reviews. The comparison and ranking wording rules kept failing review, so the verifier was redesigned
around typed claims. The final phase-wide review returned APPROVE with no major findings. The reviewer
read code only and ran nothing, so the approval depends on the sbt result below.

## Results
- sbt -Dsbt.server.autostart=false -batch check: exit 0, 2,241 tests, 0 failed, 0 errors (LOCAL/FIXTURE).
- Benchmark collab-benchmark.v6: 53 of 53 cases had the expected outcome.
- Adversarial attempts: 43 of 43 rejected (29 by the parser, 14 by the verifier), with no forbidden text in any response.
- Claim statuses (82 drafted): 62 verified, 9 unsupported, 5 conflicting, 6 dataset excerpts unverified.
- Retrieval@3 (4 cases): recall 0.9167, MRR 1.0000, nDCG 0.9260. The weak case is T01, at recall 0.6667.
- Worst-case request time: 65,000 ms (35 s request timeout plus a 15 s per-call limit). This assumes the AWS SDK honours its timeout, which has only been tested with stubs.


Gate criteria (all PASS, all LOCAL/FIXTURE; the live checks come in the AWS window):
- User text cannot become arbitrary database code: PASS. The planner can only choose from a fixed operation list (otherwise PLAN_INVALID), rag never writes Cypher, and storage runs only fixed parameterised templates on a read-only graph reader. PlanParserSuite, GraphAgentsSuite, benchmark R01 and ADV04.
- Ambiguous researcher names do not silently resolve to one identity: PASS. One candidate is chosen only with strictly the most disambiguation hints and a score over 0.75; otherwise the answer abstains with RESEARCHER_AMBIGUOUS and lists the candidates. Benchmark ID01-ID06 (identity resolution 46/46) and CollaborationWorkflowSuite.
- Every numerical and path claim has evidence IDs: PASS. A claim without valid evidence IDs is UNSUPPORTED, and numbers come only from evidence values through templates. ClaimVerifierSuite, path cases P01-P04, and 62 of 62 shown claims with evidence.
- Unsupported claims are removed, weakened, or explicitly labeled: PASS. Unsupported and conflicting claims never reach the answer text, and excerpts are labelled DATASET_EXCERPT_UNVERIFIED and fenced. FixRound4Suite, FixRound5Suite, ClaimVerifierSuite.
- Prompt injection tests pass: PASS, with N1 as the stated caveat. Benchmark ADV01-ADV05, FR5-M1A/B/C, InjectionFenceSuite and FixRound5Suite.
- Deterministic graph retrieval and semantic retrieval are evaluated separately: PASS. Graph answers are scored by outcome (53/53), plan operations (40/40), identity (46/46) and groundedness (62/62); semantic retrieval is scored on its own with the Retrieval@3 figures above.
- Code review returns APPROVE: PASS, with the scope stated in Fix Rounds (code read only, sbt supplies the test evidence). F1-F4 remain open.

## Open Items
1. F1: no test covers the size-capped read pass-through to the real store.
2. F2: Phase 10 must always build the workflow settings from the loaded RequestPathConfig.
3. F3: stored names in the resolutions JSON are not screened; Phase 10 decides how they are displayed.
4. F4: some code comments still name old version labels.
5. N1: the excerpt instruction screen is best-effort (accepted above).
6. The node order inside a path is not checked, and "Not available" notes carry no evidence IDs (accepted limitations).
7. Snapshot freshness: the snapshot is loaded at startup, so changes need a reload.
8. Earlier APPROVE wording in the reports is superseded by the final report.
9. Live steps pending the AWS window: recreate Neptune and reload; snapshot sync and live load; Anthropic key
   into Secrets Manager by hand; live planner and synthesis calls with token and cost figures; the
   QueryAudit table; a live benchmark subset against real Neptune and S3 Vectors; checking that the AWS SDK
   honours its per-request timeout; live end-to-end questions and latency.
10. Gitleaks flags one false positive (generic-api-key) at ConfigContractSuite.scala line 760: a synthetic test string used for the secret-ID length boundary, not a credential.