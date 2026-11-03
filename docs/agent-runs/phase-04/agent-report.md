Phase 4 consolidated agent report

Compiled by the orchestrator from agent reports. [V] = I checked the output or file myself. [R] = agent-reported, not verified by me.

STATUS: BLOCKED-ON. Samples gate and code review are done; human commit and the final raw round are outstanding.
OWNER: orchestrator (compiled); each agent owns its own work below
WORK ORDER: Hadoop MapReduce pipeline per docs/agent-runs/phase-04/prompt.md and the Phase 4 gate
FILES CREATED: modules/hadoop/** and tests/** additions, EMR smoke script under infra/scripts/pipeline/ [R]
FILES MODIFIED: modules/core/**, datasets/**, .claude/**, CLAUDE.md, docs/agents.md [R]. git status lists 87 entries against HEAD 0677441 [V]
COMMANDS RUN: sbt -batch check; LocalBoundedRun samples; validate-agents.sh --all; candidate stop harness
TEST RESULTS: sbt check exit 0, 594 s, 10:41:47 PM: core 512, hadoop 348, tests 177; 0 failed, 0 errors [V]
VALIDATION RESULTS: validate-agents.sh --all exit 0, RESULT: PASS (34 warnings) [V]. Code-reviewer: APPROVE, final as code review [V: I read the verdict]
ASSUMPTIONS: Determinism means two local runs on one machine. Nothing ran on EMR.
RISKS: Limits and unexplained items below; raw behaviour on final code is unobserved
MANUAL ACTION REQUIRED: Human commit; read hooks-full.diff (scratchpad; save a copy if it should outlive the session); am-3 ratification after the gate, then session restart; deletion of old raw-dblp-prefix output
BLOCKED-ON OWNER: human (commit), then hadoop-engineer (raw round)
BLOCKED-ON EVIDENCE: HEAD is still 0677441 [V]
NEXT GATE: Two raw runs on the committed code with a determinism comparison, then the final report

Agents (all [R] unless marked)

- domain-engineer: Added shared normalization, MatchCandidate and the identifier-disagreement observation to core. Weaker: the Crossref issued and venue-reject fixes are evidenced by tests only, since samples never exercise them. Open: SupportingWork.year, hashing-level surrogate refusal.
- hadoop-engineer: Built the job chain (J01 to J09) and ran the samples gate. Weaker: J05c ran only in tests; reducers were not checked line by line against the README; Part 2 feature tests were not mutation-checked. Open: final raw round.
- test-engineer: Wrote the adversarial and cross-module suite (177 tests [V]); all 10 revert predictions matched. Weaker: P27 is weaker than P28 and P29; P04, P28 and P29 were not revert-tested. Open: harness suites use --unverified-inputs, except InputVerificationThroughDriverSuite.
- dataset-engineer: Gave cut prefixes and samples their own snapshot labels; manifest 2026-11-02.1. Weaker: the samples are small and include 13 synthetic dblp records. Open: full dump absent; fetch_dblp.py --dry-run help text is wrong.
- infra-engineer: Wrote the bounded EMR smoke script. Weaker: --mode submit refuses up front and was never executed; shellcheck is not installed. Open: Terraform gaps; EMR role delete scope may be too wide (unverified, security-relevant).
- factory-engineer: Drafted am-3, hardened the fence and guard, wrote the test-stop.sh candidate. Weaker: probes are hook verdicts, not shell behaviour; the first G3 test proved less than reported and was then fixed; the harness used a stub sbt. Open: see KNOWN OPEN.
- code-reviewer: APPROVE, no blocking or major findings. Weaker: it has no shell, so its results are from reading; one G1 prediction was wrong, and core, hadoop and tests were not fully re-read in the last rounds. It does not ratify am-3.

Human decisions

- Missing year: DBLP rejects (missing-year); enrichment keeps year = None and counts WORK_WITHOUT_YEAR.
- Driver verifies inputs before any job; --unverified-inputs is off by default and recorded; s3:// refused.
- One final raw round: two runs on final code, last step before the final report.
- P01/P02 accepted: untested on the full distribution; scan required before any EMR run; download approved later.
- am-3 ratified only after the Phase 4 gate, with Option A: core records the disagreement, Hadoop counts it, entity resolution owns its meaning.
- EMR submit is human-only; only the human stages, commits and pushes; no agent deletes data.
- Fence is a guardrail, not a security boundary, with one final hardening round. Narrow exceptions: K1 (cd -, variables in cd), then G1 and G3.
- Nameless venues, topics and institutions: field rejects.
- test-stop.sh skip-if-unchanged approved. Human installed it at 22:51 (diff sha256 46c4f9fd... matched, no rejects, no check running). Installed file equals the reviewed candidate, cmp exit 0 [V].
- 2026-11-03: human accepted P03, P04, P30, R06, R09 and the lone-surrogate output limit (CommonSuite.scala:354) as documented limits.

Accepted limits and KNOWN OPEN

- Limits pinned by tests: 9. Human-accepted: P01, P02 (earlier), and P03, P04, P30, R06, R09 plus the lone-surrogate output limit (CommonSuite.scala:354) on 2026-11-03. Hashing refusal (IllFormedTextSuite.scala:178): human deferred until before RAG.
- KNOWN OPEN: 31 in --all [V], plus 3 ownership warnings [V]. Most serious: cd hadoop core reaches another owner's territory (zsh behaviour traced by reading, not run).
- Flake trade-off, accepted: a flake such as Cannot initialize Cluster can replay for up to 24 hours unless .git/claude-hooks/last-failure is deleted.
- last-pass limit: it hashes source paths only, so a non-source edit after a pass can exit 0 with no rerun.
- Open before any EMR run: P01/P02 full-file scan, s3:// mapping, one-mapper gzip limit, Terraform gaps, IAM denying AddJobFlowSteps, RunJobFlow and S3 delete.
- Over-refusals: documented in docs/agents.md §6.

Unexplained

- Single Cannot initialize Cluster failure; the munit-timeout theory doesn't fit. It didn't recur in the final check [V].
- ChainIntegrationSuite drift from 170 s to 200 s.
- last-pass stayed at 19:04 across later stops [V]. Likely cause is unchanged content hashes, unconfirmed.

Samples gate (hadoop-engineer's report [R] except where marked)

- Run 1 vs run 2: 377 files each, 0 differ, cmp exit 0 on both pairs, identical counters.
- Outputs 73bfb819e610852908efc72d0588a061cfce73e5ca82657de386c7483a7548ce; counters 1fd4e5005a8723357444c7a345e08cda70fef465d11b4ba93bf0844438e1193e. Same as the previous gate.
- Manifest 28a59f63...3439; inputs-verified 1 on 23 of 23 jobs; commit 0677441, dirty=true, so run IDs do not name the code that ran.
- Partitions: 4 reducers on every job; 3 outputs have fewer part files because empty ones aren't created.
- Rejects: 13 (10 record, 3 field). J01 9; J02 openalex 3; J02 opencitations 1. [V: counters-run1.tsv and rejected-file line counts agree; supersedes my earlier figure of 12]
- Conflicts: 2 in J04b (observations, not rejects).
- Max team size: dblp 10, openalex 10, crossref 6. Largest pair expansion: 45, 45, 15.
- Largest blocking group: 8. Largest exact-identifier group: 6.
- Job graph, contracts and paths: modules/hadoop/README.md and the gate output under modules/hadoop/target/bounded-run/samples.

Sample figures do not predict raw or full-dump behaviour.

Final-tree evidence

- sbt check ran before the last validator edits and the hook install. Code-reviewer found no path from validate-agents.sh into sbt check; no rerun was done.
- Installed hook not yet observed on a real stop under Claude Code.
- Samples gate predates the last hook edits; no Scala changed since, per agent reports. File search found only TeamAndExportTasks.scala newer than 19:04 (19:08:57, before the 19:38 gate) [V].

Raw runs: pending

Not run on final code. Commit hash, digests, counters, rejects, partition counts, maxima and determinism comparison are all pending. Earlier raw figures predate the migration and must not be quoted.