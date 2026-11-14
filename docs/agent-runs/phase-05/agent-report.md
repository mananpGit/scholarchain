Phase 5 consolidated agent report

Compiled by the orchestrator from agent reports in this session.
[V] = I checked the output or file myself. [R] = agent-reported, not verified by me. [I] = inferred.

STATUS: COMPLETE. Entity resolution is built (er-policy-v2), reviewed, repaired and verified; the review queue is frozen.
  Gold-set metrics are PENDING HUMAN LABELS. One major code-review finding (finding 1) is open and deferred.
  Evidence: evaluation-report-PENDING.json; sbt check exit 0 on the final tree on 2026-11-13 (689 s) [V],
  plus three passing runs on the previous tree on 2026-11-12 [V].

OWNER: orchestrator (compiled). Each agent owns its own work:
  - entity-resolution-engineer (modules/entity-resolution/**)
  - domain-engineer (modules/core/**)
  - hadoop-engineer and test-engineer (test-stability fixes)
  - code-reviewer (two review passes)
  - dataset-engineer (Python test run only)

WORK ORDER: Phase 5 entity resolution against the Phase 3 contracts and the Phase 4 run B MatchCandidate records
  (modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/run2/).
  Rounds:
    (1) Build: exact-ID policy, features, versioned policy, conflicts, bounded fake-LLM adjudication with cache,
        stratified review queue, evaluation harness, Run B carry-overs 1-5.
    (2) Core changes (repository-URL identifier, title markup), then er-policy-v2 rule fixes (items 0-9),
        freezing review-queue-v1.
    (3) code-reviewer review (checks a-e), then one repair round (repair-01..08), plus human decisions 1-4.
    (4) Verification pass; diagnosis of two intermittent test failures; test-stability fix (repair-09);
        three sbt check runs.
    (5) Second code-reviewer pass on the repair round and repair-09 (checks a-f); minor findings fixed in
        repair-10; findings 1 and 8 left open by human decision; one sbt check.
  Source: the human's work orders in this session.

FILES CREATED:
  - modules/entity-resolution/src/main/** and src/test/**: whole module new and untracked [V: git status].
    Includes er-policy-v1.json, er-policy-v2.json, llm-adjudication-v1.schema.json, POLICY-CHANGELOG.md,
    review-queue-v1-labeling-guide.md, the synthetic-not-gold fixture, and probe/LabelLeakProbe.scala.
  - modules/core/src/test/: RepositoryUrlSuite.scala, TitleMarkupSuite.scala, golden/v1/ExactIdentifierEntry.json,
    golden/v1/ExactIdentifierMatch.json, golden/v3/WorkRecord.json [V: git status].
  - tests/src/test/scala/scholarchain/tests/hadoop/ScratchKeepSuite.scala [V: git status].
  - docs/agent-runs/phase-05/: human-gate.md, agent-report.md, commit.txt and phase-05-evidence/
    (49 files including repair-09.md and repair-10.md) [V: find | wc -l]. The human copied these;
    agents are fenced out of docs/agent-runs/.
  - Generated, git-ignored, not for commit:
      modules/entity-resolution/target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0/ (v2 run)
      run=2ce73daf243131b5db33d8cf840f06c4/ (superseded v1 run)
      target/er-phase05-repair/
      target/phase-05-evidence/
    [V: ls]

FILES MODIFIED:
  - modules/core/src/main/: ExternalIds.scala, Bibliographic.scala, Enums.scala, ExactIdentifiers.scala,
    SchemaVersions.scala. Schema bumps: WorkRecord 3->4, ExactIdentifierEntry/Match 1->2.
    [V: git status; bumps R: domain-engineer report]
  - modules/core/src/test/: golden ExactIdentifierEntry.json, ExactIdentifierMatch.json, WorkRecord.json;
    EnumWireSuite, ExactIdentifierSuite, NormalizationSuite, SchemaVersionSuite [V: git status].
  - modules/entity-resolution/src/main/ (repair-10): QueueStaging.scala, DecisionPipeline.scala, Inspect.scala,
    ConstrainedClustering.scala (comment only) [R: repair-10.md].
  - modules/entity-resolution/src/test/ (repair-10): DecisionPipelineSuite.scala, LabelIsolationSuite.scala,
    probe/LabelLeakProbe.scala [R: repair-10.md].
  - modules/hadoop/src/test/scala/scholarchain/hadoop/pipeline/InputVerificationSuite.scala:
    munitTimeout set to 120 s [V: git status; diff R: hadoop-engineer].
  - tests/src/test/scala/scholarchain/tests/hadoop/Harness.scala: keeps a suite's scratch folder when any test fails,
    including beforeEach/afterEach failures (repair-10) [V: git status; diff R: test-engineer].
  - tests/src/test/scala/scholarchain/tests/hadoop/ScratchKeepSuite.scala: 5 more tests in repair-10 [R].
  - Not modified: build.sbt, project/, datasets/, .claude/, CLAUDE.md, docs/agents.md.
    [V: git status --short, none in those paths]

COMMANDS RUN:
  - Entity-resolution DecisionPipeline on run2, three times: round 1 exit 0 in 471.9 s; v2 exit 0 in 514.9 s;
    repair rerun to a new directory exit 0 in 515 s [R: commands-and-exit-codes.txt,
    repair-commands-and-exit-codes.txt]. Not rerun after repair-10; v2 outputs on disk are the verified ones.
  - Evaluation harness on the frozen queue (PENDING) and on the synthetic-not-gold fixture: exit 0
    [R: commands-and-exit-codes.txt].
  - Inspect --compare-a/--compare-b (decision comparison): exit 0 [R; result line V: repair-decision-comparison.txt].
  - sbt -batch check:
      * many agent runs [R]
      * orchestrator runs on 2026-11-12: two failed runs, then three passing runs [V]
      * orchestrator run after repair-10: one passing run, 689 s [V]
  - testOnly reruns of InputVerificationSuite and ScannerCapAndSurrogateSuite [V].
  - Diagnosis reruns: test-engineer 6 runs of tests/test (one also ran hadoop/test); hadoop-engineer 4x hadoop/test
    plus 1x sbt check [R].
  - Dataset tests: python3 -I datasets/tests/test_datasets.py -v [R: dataset-engineer]; and
    python3 -B -m unittest discover -s datasets/tests -p "test*.py" run by the human: Ran 152 tests, OK [V].
  - Orchestrator checks: shasum -a 256 -c review-queue-v1-checksums.txt; cut -f24,25 on the labeling template;
    diff -rq between the docs and target evidence folders; git status [V].
  - Fence refusals (none retried in another form):
      $(...) substitution; xargs; heredoc; sed -i; awk; python3 -c; zgrep; find -exec; $'\t' quoting;
      a for loop; nproc; unzip; javap; git check-ignore; a redirect to the scratchpad;
      python3 for the orchestrator
    [V for the orchestrator's; R for the agents']

TEST RESULTS:
  - sbt -batch check on the final tree (after repair-10), nothing else running, exit 0 in 689 s [V: task output]:
      core 543/543, hadoop 361/361, entity-resolution 149/149 (was 134, +15), tests/ 186/186 (was 181, +5)
  - Three earlier consecutive runs on the previous tree (before repair-10), all exit 0 [V]:
      core 543/543, hadoop 361/361, entity-resolution 134/134, tests/ 181/181; times 702 s, 618 s, 560 s
  - Earlier on 2026-11-12, two orchestrator runs failed [V]:
      * hadoop InputVerificationSuite timed out (30.823 s), 360/361
      * tests/ ScannerCapAndSurrogateSuite R21 IllegalStateException, 176/177
    Both are explained in repair-09.md.
  - The six "kept scratch" lines in the final run come from probe tests in ScratchKeepSuite that fail on purpose;
    they are not real suite failures [R].
  - Dataset tests: Ran 152 tests, OK, exit 0 [V: human run; R: dataset-engineer]. git status datasets was clean
    afterwards [V].
  - None of the new repair-10 tests was run against the pre-fix code, so "each test catches its bug" is reasoned,
    not shown [R: repair-10.md].
  - Gold-set evaluation: NOT RUN. Labels are pending [V: evaluation-report-PENDING.json name;
    235 blank label rows checked by cut].
  - Synthetic-not-gold harness check: passed. It is not a result [R: harness-check-synthetic-not-gold.json].

VALIDATION RESULTS:
  - Frozen queue: all five files OK against review-queue-v1-checksums.txt, in both the target and docs evidence folders,
    and again after repair-10. The label and label_notes columns are blank on all 235 rows [V].
  - Policy: er-policy-v2.json sha256 ee320bd2...64e5e matches PolicyConfigSuite.scala:15 and both run reports [V].
    Thresholds: accept 0.9, reject 0.4, LLM band 0.6-0.9, budget 2000, as stated in POLICY-CHANGELOG.md:15 [V].
    Policy hash and POLICY-CHANGELOG.md unchanged by repair-10 [R].
  - Decision counts agree across run-report.json, run-report-repair.json and the sums of match-path-metrics.tsv [V]:
      accepted 2,797,769 / rejected 6,082,201 / unresolved 523,886 / conflict 3,117
    Unresolved rate 0.0557 [R].
  - Repair rerun: "decision sets UNCHANGED"; canonical multiset digests equal for all four sets
    [V: repair-decision-comparison.txt]. No decisions or run outputs were regenerated after repair-10 [R].
  - First code review: REQUEST CHANGES [R].
      * Check a (label leakage): PASS for the code; the enforcement test could be bypassed.
      * Check b (no merge across a conflict): FAIL.
      * Check c (same-record rule on every path): PASS in effect, one route FAIL.
      * Check d (preprint-version rule scope): PASS.
      * Check e (policy source and pin): PASS.
    Repairs: M1, M2, M3, M4, m1, m2 (tests only) and m3 fixed in repair-01..08; m4 and m5 deferred.
  - Second code review (repair round and repair-09): REQUEST CHANGES, 2 major and 8 minor [R].
      * a. Queue protection: FAIL, narrow. Existing files never overwritten; two gaps (findings 2, 3), fixed in repair-10.
      * b. Conflict before cluster membership: FAIL. One bypass on the exact-pair emission path (finding 1).
        OPEN, deferred by the human. 0 affected pairs in this run, so no decision is affected.
      * c. The 68 merge blocks only restrict: PASS for decisions and this run's clusters (new block reason counted 0 times).
      * d. Label-isolation test: the four probe bypasses are caught. Two bypasses remain open (run-time labeling path,
        column-index access); the real fix is moving eval into its own sbt project (build-engineer).
      * e. Preprint negative tests: PASS.
      * f. repair-09: PASS. Test-only; a green run keeps no scratch folder.
    Finding 8 (reason column in cluster-blocked-accepts.tsv inferred from DOIs, not from the blocking rule): OPEN,
    recorded as a limitation. Findings 2, 3, 4 (partly), 5, 6, 7, 9, 10 applied or documented in repair-10.md.
    The repair-10 changes were NOT independently re-reviewed [V: no review was run after them].
  - Leakage, orchestrator check: outside eval/, queue files are only written (ReviewQueue, DecisionPipeline)
    or hashed (QueueStaging via Digest.sha256File). Only eval/LabelLoader and eval/Evaluation parse labels
    [V: grep of src/main].
  - Clusters: 419,446 researcher clusters, largest 252 (767 without constraints), 0 giant;
    0 conflict pairs in one cluster with constraints [R: run-report-repair.json, cluster-size-distribution.tsv].
  - Blocking recall [R: blocking-recall.tsv, block-size-limits.tsv]:
      * fuzzy-path silver recall 0.7272
      * person-level connectivity 0.9599 (33,588 of 34,990 ORCID groups)
      * limit-100 recall 0.9121; limit-200 recall 0.9777 (not applied)

ASSUMPTIONS:
  - Silver recall uses same-ORCID pairs, which over-represent records that carry ORCIDs [R: blocking-recall.tsv caveat].
  - "Common name" for queue strata means a surname with at least 500 loaded mentions [R].
  - Preprint-version accepts apply only to pairs that would otherwise be CONFLICT: cross-source, year gap <= 1 [R].
  - decidedAt is fixed at 2026-11-06T16:00:00Z for reproducible bytes [R].
  - The repair rerun seeded a byte-identical copy of the LLM cache [R].
  - Run=2d15ada20e845d426f38ea57231e7ad0 is the Phase 6 input and run=2ce73daf243131b5db33d8cf840f06c4 is superseded
    [I from run order and policy versions].
  - The phase-04c evidence commit hash is 48c342e6db905853ba4731c20105c6734b41c17a [V: confirmed by the human
    against the git log subject "phase-04c: run B evidence and files"].

RISKS:
  - Finding 1 (major, OPEN, deferred): accepted exact-ID pairs are written without the conflict check
    (DecisionPipeline.scala, exact-pair emission). A pair spanning two parts of a blocking conflict group could get
    both ACCEPTED and CONFLICT. 0 affected pairs in this run. The fix changes decision logic [R: repair-10.md,
    limitations.md item 7].
  - Finding 8 (OPEN): reason text in cluster-blocked-accepts.tsv is inferred from DOIs [R: limitations.md item 8].
  - Label-scan bypasses remain (run-time labeling path, column-index access). Label isolation is enforced by a test,
    not by the build [R: repair-10.md].
  - beforeAll failures still do not keep the scratch folder [R].
  - The repair-10 tests were not run against the old code, and repair-10 was not independently reviewed.
  - Provenance in the decision outputs names commit 48c342e with a dirty tree, because the code was uncommitted
    when the run was made [R].
  - The R21 IllegalStateException cause is UNKNOWN (0 of 6 reruns reproduced it) [R: repair-09.md].
    The scratch-keeping change only captures evidence next time.
  - Known exposure, not audited: other suites that run whole job chains under munit's default 30 s timeout
    (for example RobustnessSuite, MixedSnapshotLabelsSuite, tests/ adversarial suites) [R: repair-09.md].
  - Deferred findings, which would change outputs or the policy hash [R: limitations.md]:
      m4: constants outside the policy
      m5: an absent name_ambiguity counts as unambiguous
  - Top researcher clusters are DBLP-key driven, and the 2.16M DBLP-key deterministic accepts are unmeasured until
    labelled [R].
  - Documented limitations [R: limitations.md, cluster-blocked-accepts.tsv]:
      * 3,717 distinct same-DOI record pairs (6,654 keyed pairs, Hadoop J06a counter) are not written as decisions;
        they are listed in work-clusters.tsv.gz
      * 14 preprint pairs with a year gap over 1 stay rejected
      * the queue has 235 rows with four empty strata
      * the 24 shared-DOI accepts are cluster-blocked
  - 253,539 researcher band pairs are UNRESOLVED only because of the 2,000-call LLM budget; the real LLM client is
    deferred [R].
  - The repository-URL rule changed 0 decisions; the v2 empty-set guards fired 0 times [R].
  - The core title v4 rule changes Hadoop normalised titles and block keys on any Phase 4 rerun [R: domain-engineer].
  - target/ is git-ignored, so `sbt clean` deletes the run outputs and the target evidence copy.
    The frozen queue is backed up in docs/ and in ~/CS441/backups/phase-05-queue/ [V].
  - The fence is a text scanner, not a sandbox; the M4 bytecode scan misses run-time-built literals [R: repair-04.md].

MANUAL ACTION REQUIRED:
  - Commit the Phase 5 changes: core, entity-resolution src, the hadoop and tests test files,
    docs/agent-runs/phase-05/ and the 4c gate edit. Record the hash in commit.txt.
  - Fill the "Commit Hash (evidence files)" line in docs/agent-runs/phase-04c/human-gate.md:4 with
    48c342e6db905853ba4731c20105c6734b41c17a.
  - Merge the human labels into a copy of review-queue-v1-labeling.tsv (same / different / unsure), keep it outside
    git until commit 1 is pushed, then run the evaluation harness (calibration for threshold sensitivity,
    held-out for reported metrics).
  - Decide on the finding 1 fix (planned as a separate task after the first commit) and the deferred real LLM run.

BLOCKED-ON OWNER: none for Phase 5 completion. Recommendations not routed, by human decision or deferral:
  - build-engineer: move eval into its own sbt project; fix the version-ledger lint on `http://host:80` literals.
  - hadoop-engineer: J04 repository-URL entries; cross-source keys emitted as missing instead of "disagree";
    empty-set Jaccard as missing; exact-ID collapse before blocking; block-limit rerun.
  - domain-engineer: markup stripping in personName; source-record alias contract (declined by the human).
  - spark-engineer: settle SupportingWork.year: Int for undated works.
  - test-engineer and hadoop-engineer: timeout audit (declined by the human).
  - entity-resolution-engineer: finding 1 (conflict check on the accepted exact-ID path) and finding 8, deferred
    by the human.

BLOCKED-ON EVIDENCE: none

NEXT GATE: Human gate (human-gate.md and commit). Then the finding 1 fix as a separate task, human labelling merged
  and the held-out evaluation (calibration for threshold sensitivity, held-out for weighted metrics), the deferred
  real LLM adjudication run, and match-policy review of er-policy-v2.