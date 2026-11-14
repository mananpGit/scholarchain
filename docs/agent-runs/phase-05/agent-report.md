Phase 5 consolidated agent report

Compiled by the orchestrator from agent reports in this session.
[V] = I checked the output or file myself. [R] = agent-reported, not verified by me. [I] = inferred.

STATUS: COMPLETE. Entity resolution is built (er-policy-v2), reviewed, repaired and verified; the review queue is frozen.
  Held-out gold-set evaluation was run on 2026-11-14 on the human-labeled queue (see TEST RESULTS). Finding 1 was fixed in repair-11 (no decision or cluster changed on run B).
  Evidence: evaluation-report.json (evaluation-report-PENDING.json kept as history); sbt check exit 0 on the final tree on 2026-11-14 (604 s) [R],
  plus one passing run after repair-10 on 2026-11-13 (689 s) [V] and three on the previous tree on 2026-11-12 [V].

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
    (6) Finding 1 fix (repair-11): conflict check on every accepted exact-ID pair; rerun on run B to
        target/er-phase05-fix1; comparison against the v2 run; one sbt check.
    (7) Human labeling of the 235-row queue; held-out evaluation harness run on the labeled file.
  Source: the human's work orders in this session.

FILES CREATED:
  - modules/entity-resolution/src/main/** and src/test/**: whole module, committed in 02cb0bc71526856f4cc3c6a4a81eeab447fe8ba9.
    Includes er-policy-v1.json, er-policy-v2.json, llm-adjudication-v1.schema.json, POLICY-CHANGELOG.md,
    review-queue-v1-labeling-guide.md, the synthetic-not-gold fixture, and probe/LabelLeakProbe.scala.
  - modules/core/src/test/: RepositoryUrlSuite.scala, TitleMarkupSuite.scala, golden/v1/ExactIdentifierEntry.json,
    golden/v1/ExactIdentifierMatch.json, golden/v3/WorkRecord.json [V: git status].
  - tests/src/test/scala/scholarchain/tests/hadoop/ScratchKeepSuite.scala [V: git status].
  - docs/agent-runs/phase-05/: human-gate.md, agent-report.md, commit.txt and phase-05-evidence/
    (56 files including repair-09.md, repair-10.md, repair-11.md, repair-11-logs/ with 5 logs, and evaluation-report.json);
    sbt-check.log (614 KB) is git-ignored and kept locally only [V: find | wc -l]. The human copied these;
    agents are fenced out of docs/agent-runs/.
  - Outside git: ~/CS441/backups/phase-05-queue/review-queue-v1-labeled.tsv (human labels, sha256
    ec278e75cebf3564a9d4183d385acd8f8d5d5de7ec441d9c79722349a1a35e44) and harness-out/evaluation-report.json [V].
  - Generated, git-ignored, not for commit:
      modules/entity-resolution/target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0/ (v2 run)
      run=2ce73daf243131b5db33d8cf840f06c4/ (superseded v1 run)
      target/er-phase05-repair/
      target/er-phase05-fix1/
      target/er-phase05-fix1-evidence/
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
  - modules/entity-resolution/src/main/ (repair-11): ExactIdResolution.scala (conflict check after all groups
    are resolved), DecisionPipeline.scala (two new counters, both 0 in this run) [V: git status; content R].
  - modules/entity-resolution/src/test/ (repair-11): DecisionPipelineSuite.scala, ExactIdResolutionSuite.scala
    ("known open: finding 1" converted to a normal test, 4 new tests) [V: git status; content R].
  - Not modified: build.sbt, project/, datasets/, .claude/, CLAUDE.md, docs/agents.md.
    [V: git status --short, none in those paths]

COMMANDS RUN:
  - Entity-resolution DecisionPipeline on run2, three times: round 1 exit 0 in 471.9 s; v2 exit 0 in 514.9 s;
    repair rerun to a new directory exit 0 in 515 s [R: commands-and-exit-codes.txt,
    repair-commands-and-exit-codes.txt]. Rerun once after repair-11 to target/er-phase05-fix1, exit 0 in 587.5 s [R]. v2 outputs remain the Phase 6 input.
  - Evaluation harness on the frozen queue (PENDING) and on the synthetic-not-gold fixture: exit 0
    [R: commands-and-exit-codes.txt].
  - Evaluation harness (scholarchain.er.eval.Evaluation) on the labeled queue, run by the human on 2026-11-14:
    exit 0, 1 s, "HELD-OUT RESULTS: 235 rows", report 48,992 bytes; labeled file hash unchanged afterwards;
    git status clean [V].
  - Inspect --compare-a/--compare-b (decision comparison): exit 0 [R; result line V: repair-decision-comparison.txt].
  - sbt -batch check:
      * many agent runs [R]
      * orchestrator runs on 2026-11-12: two failed runs, then three passing runs [V]
      * orchestrator run after repair-10: one passing run, 689 s [V]
      * one run after repair-11, exit 0, 604 s [R]
  - testOnly reruns of InputVerificationSuite and ScannerCapAndSurrogateSuite [V].
  - Diagnosis reruns: test-engineer 6 runs of tests/test (one also ran hadoop/test); hadoop-engineer 4x hadoop/test
    plus 1x sbt check [R].
  - Dataset tests: python3 -I datasets/tests/test_datasets.py -v [R: dataset-engineer]; and
    python3 -B -m unittest discover -s datasets/tests -p "test*.py" run by the human: Ran 152 tests, OK [V].
  - Orchestrator checks: shasum -a 256 -c review-queue-v1-checksums.txt; cut -f24,25 on the labeling template;
    diff -rq between the docs and target evidence folders; git status [V].
  - Label merge checks, human run on 2026-11-14: label counts by column 24 (93 same, 115 different, 27 unsure);
    diff of columns 1 to 23 against the blank template printed nothing; five-file checksum check on the
    backup folder all OK [V].
  - Accepted-decision path count, human run on 2026-11-14: grep of "path:" entries over decisions/accepted/part-*:
    deterministic-bibliographic 2,157,464 + 124, exact-id 453,317 + 117,160, probabilistic 69,704; total
    2,797,769 [V].
  - Inspect --compare-a (v2) --compare-b (fix1): decision sets UNCHANGED, canonical digests equal for all four sets, exit 0 [V: human run 1024 s]. 
  - shasum of researcher-clusters.tsv.gz, work-clusters.tsv.gz, identifier-conflicts.jsonl: identical in v2 and fix1 [V].
  - Fence refusals (none retried in another form):
      $(...) substitution; xargs; heredoc; sed -i; awk; python3 -c; zgrep; find -exec; $'\t' quoting;
      a for loop; nproc; unzip; javap; git check-ignore; a redirect to the scratchpad;
      python3 for the orchestrator; od -c; git -C; a time wrapper on sbt [R]
    [V for the orchestrator's; R for the agents']

TEST RESULTS:
  - sbt -batch check on the final tree (after repair-11), exit 0 in 604 s [R]:
      core 543/543, hadoop 361/361, entity-resolution 153/153 (was 149, +4), tests/ 186/186
  - One earlier run after repair-10 (689 s): entity-resolution 149/149 [V].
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
  - repair-11: the converted finding 1 test failed on the old main code (1 of 28 failed, exit 1) [R]. Three of the
    four new tests use the new counters and cannot run on old code [R: repair-11.md].
  - Gold-set evaluation (er-gold-evaluation-v2, dataStatus "HELD-OUT RESULTS") on the human-labeled queue:
    235 rows; 208 labelled same/different, 27 unsure, 0 unlabelled; calibration split 69 rows, held-out split 166
    rows (145 labelled: 104 researcher, 41 work) [R: evaluation-report.json, read by the assistant; human to confirm].
      * Researcher held-out: precision 40/44 = 0.909, recall 40/46 = 0.870; stratum-weighted precision 0.990
        (CI 0.983 to 0.998), recall 0.956 (CI 0.929 to 0.985) [R].
      * Researcher by path: exact-id and deterministic-bibliographic no errors on labelled rows; probabilistic
        10 labelled accepts, 4 wrong (rq-0029, rq-0118, rq-0156, rq-0013) [R].
      * Work held-out: precision 12/12, recall 12/20 = 0.60 (stratum-weighted 0.78); all 8 misses are CONFLICT with
        reason doi-disagree;bibliographic-match; no work false positives [R].
      * LLM-band rows (10 labelled researcher rows) are all UNRESOLVED because the client was the fake one [R].
      * Calibration-split threshold-sensitivity rows are not results and are not quoted here.
  - Synthetic-not-gold harness check: passed. It is not a result [R: harness-check-synthetic-not-gold.json].

VALIDATION RESULTS:
  - Frozen queue: all five files OK against review-queue-v1-checksums.txt, in both the target and docs evidence folders,
    and again after repair-10. The label and label_notes columns are blank on all 235 rows of the frozen template [V].
  - Labeled file: 236 lines (header + 235); labels in column 24: same 93, different 115, unsure 27; columns 1 to 23 identical
    to the blank template; kept outside git; sha256 ec278e75cebf3564a9d4183d385acd8f8d5d5de7ec441d9c79722349a1a35e44
    (an earlier hash 31a89d290615fabeb365aa109460175741f283a5e0c98b88d3bc30737a72cc58 predates two label_notes added for
    rq-0028 and rq-0089; the final hash is the one above and was unchanged by the harness run) [V].
  - Accepted decisions: every row has a path: entry in rulesFired; path counts sum to 2,797,769 (researcher and work
    pairs together); probabilistic count 69,704 matches match-path-metrics.tsv [V].
  - Policy: er-policy-v2.json sha256 ee320bd2...64e5e matches PolicyConfigSuite.scala:15 and both run reports [V].
    Thresholds: accept 0.9, reject 0.4, LLM band 0.6-0.9, budget 2000, as stated in POLICY-CHANGELOG.md:15 [V].
    Policy hash and POLICY-CHANGELOG.md unchanged by repair-10 and repair-11 [R].
  - Decision counts agree across run-report.json, run-report-repair.json and the sums of match-path-metrics.tsv [V]:
      accepted 2,797,769 / rejected 6,082,201 / unresolved 523,886 / conflict 3,117
    Unresolved rate 0.0557 [R].
  - Repair rerun: "decision sets UNCHANGED"; canonical multiset digests equal for all four sets
    [V: repair-decision-comparison.txt]. No run outputs were regenerated in place after repair-10; the repair-11 rerun wrote to a new folder (er-phase05-fix1) [R].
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
        FIXED in repair-11. 0 affected pairs in this run; decisions unchanged.
      * c. The 68 merge blocks only restrict: PASS for decisions and this run's clusters (new block reason counted 0 times).
      * d. Label-isolation test: the four probe bypasses are caught. Two bypasses remain open (run-time labeling path,
        column-index access); the real fix is moving eval into its own sbt project (build-engineer).
      * e. Preprint negative tests: PASS.
      * f. repair-09: PASS. Test-only; a green run keeps no scratch folder.
    Finding 8 (reason column in cluster-blocked-accepts.tsv inferred from DOIs, not from the blocking rule): OPEN,
    recorded as a limitation. Findings 2, 3, 4 (partly), 5, 6, 7, 9, 10 applied or documented in repair-10.md.
    The repair-10 and repair-11 changes were NOT independently re-reviewed [V: no review was run after them].
  - Repair-11 rerun vs v2: four decision sets UNCHANGED, canonical digests equal (2,797,769 / 6,082,201 /
    523,886 / 3,117); raw-line digests differ only because provenance names the new folder; cluster and
    conflict-report files byte-identical [V: Inspect output and shasum, human run].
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
  - The fix1 rerun used the same decidedAt and a byte-identical copy of the LLM cache [R].
  - The estimate of 12k to 48k wrong probabilistic accepts extrapolates a 10-row sample (precision interval about
    0.31 to 0.83 applied to 69,704 pairs) [I].
  - Labels came from one reviewer who used the review-queue evidence columns only [V: human statement].

RISKS:
  - Probabilistic accepts: 69,704 pairs (about 2.5% of accepts), sampled precision about 0.6 (4 of 10 wrong; scores 0.90
    to 0.99, different people with near-identical names). Estimated 12k to 48k wrong [I]. Not fixed in Phase 5;
    Phase 6 must not merge on them.
  - Labels for DBLP-key and ORCID rows used the same identifiers as the exact-id and deterministic rules, so precision on
    those paths measures agreement with the rule, not independent truth. One reviewer. The 95% intervals on those paths
    are degenerate [1, 1]; do not quote them. Recall covers decided pairs only.
  - Work recall 0.60 is all CONFLICT on same-paper pairs with two DOIs; they stay unmerged.
  - The 2,797,769 accepted rows cover researcher and work pairs together and contain duplicate pairs.
  - Finding 8 (OPEN): reason text in cluster-blocked-accepts.tsv is inferred from DOIs [R: limitations.md item 8].
  - Label-scan bypasses remain (run-time labeling path, column-index access). Label isolation is enforced by a test,
    not by the build [R: repair-10.md].
  - beforeAll failures still do not keep the scratch folder [R].
  - The repair-10 tests were not run against the old code, and repair-10 and repair-11 were not independently reviewed.
  - Provenance in the decision outputs names commit 48c342e with a dirty tree, because the code was uncommitted
    when the run was made [R]. The fix1 rerun also records 48c342e with a dirty tree and is equivalence evidence only.
  - The R21 IllegalStateException cause is UNKNOWN (0 of 6 reruns reproduced it) [R: repair-09.md].
    The scratch-keeping change only captures evidence next time.
  - Known exposure, not audited: other suites that run whole job chains under munit's default 30 s timeout
    (for example RobustnessSuite, MixedSnapshotLabelsSuite, tests/ adversarial suites) [R: repair-09.md].
  - Deferred findings, which would change outputs or the policy hash [R: limitations.md]:
      m4: constants outside the policy
      m5: an absent name_ambiguity counts as unambiguous
    - Top researcher clusters are DBLP-key driven; the 2.16M DBLP-key deterministic accepts were checked only on 27
    labelled rows, and those labels share identifiers with the rule.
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
  - A pair ACCEPTED by two exact-ID groups is written twice, so 2,797,769 is not a distinct-pair count.
    Phase 6 dedupes by record-pair key [R].
  - If a future run converts pairs, acceptedDecisionPairs in the conflict report overstates by the converted pairs;
    two new counters record the conversions (0 today) [R].

MANUAL ACTION REQUIRED:
  - Commit 1 pushed: 02cb0bc71526856f4cc3c6a4a81eeab447fe8ba9 (the 4c gate line is filled). Commit 2 (finding 1 fix and
    repair-11 evidence) pushed: 7e2097ae7296621beab606963c23064678ac5ba1. Commit 3 (labeled held-out evaluation and findings): see git log,
    subject "phase-05: labeled held-out evaluation, findings".
  - Decide on the deferred real LLM run.

BLOCKED-ON OWNER: none for Phase 5 completion. Recommendations not routed, by human decision or deferral:
  - build-engineer: move eval into its own sbt project; fix the version-ledger lint on `http://host:80` literals.
  - hadoop-engineer: J04 repository-URL entries; cross-source keys emitted as missing instead of "disagree";
    empty-set Jaccard as missing; exact-ID collapse before blocking; block-limit rerun.
  - domain-engineer: markup stripping in personName; source-record alias contract (declined by the human).
  - spark-engineer: settle SupportingWork.year: Int for undated works; refine Phase 5 researcher clusters using
    exact-id and deterministic-bibliographic accepts only, storing probabilistic accepts as possibleSame edges (Phase 6).
  - test-engineer and hadoop-engineer: timeout audit (declined by the human).
  - entity-resolution-engineer: finding 8, deferred by the human.

BLOCKED-ON EVIDENCE: none

NEXT GATE: Human gate (human-gate.md and commit 3); then Phase 6 (refined clusters excluding probabilistic merges), the deferred real LLM adjudication run, and match-policy review of er-policy-v2.