# Repair 10: code-review findings 2, 3, 5, 7, 4, 9, and 6 (staging, tooling, tests, and a comment)

## Scope and rule
The human approved the plan. A fix was applied only if it is test-only or clearly safe and cannot
change decisions, the frozen queue, or the policy file. No fix needed more than that, so every
listed finding was applied. Nothing was regenerated: the DecisionPipeline was not rerun on run2,
and no run output was touched. Findings 1 and 8 were not applied, by human decision (see below).

Production files changed: `QueueStaging.scala` (evidence staging only), `DecisionPipeline.scala`
(a refusal before any write, plus a pure path helper), `Inspect.scala` (a read-only tool), and
`ConstrainedClustering.scala` (a comment only). No scoring, rule, threshold, clustering, or
decision-building code changed. `er-policy-v2.json` and `POLICY-CHANGELOG.md` were not edited.

About "fails without the change": the instructions allowed one `entityResolution/test` run, so,
unlike repair-01 to repair-09, no test was run against the old code with the fix disabled. For
each test the reason it would fail on the old code is stated below, but that was not executed.

## Finding 2 (Major): staging when the evidence checksum list is absent. APPLIED
- Before (`QueueStaging.scala`, old lines 85-107): with no checksum list, each absent queue file
  was copied next to existing files from another queue, and a checksum list was written that did
  not describe the files in the folder.
- Change (`QueueStaging.freezeInto`): when the list is absent, the files in the folder are
  compared one by one by SHA-256 digest (no file content is read). Nothing is copied, no list is
  written, and every file is `SkippedOtherQueue` (counted as
  `review/evidence-copy/other-frozen-queue-present-skipped`, with a log line) in two cases. The
  first is when an existing file other than the labeling template differs. The second is when the
  labeling template differs and no other existing file matches to show that it belongs to this
  queue. The second case is stricter than the reviewer's wording: a labeled file with nothing to
  confirm which queue it belongs to is not paired with this run's decisions file. Otherwise
  staging works as before. The list is written only if every staged file other than the labeling
  template equals this run's file. Behaviour when the list is present (the real evidence folder)
  is unchanged.
- Tests (`DecisionPipelineSuite`):
  - `finding 2: no checksum list and matching files: left as is, and the list is written`
    (coverage; this also passed on the old code).
  - `finding 2: no checksum list and a different queue's files: nothing copied, no list`. The old
    code wrote a list describing the new queue, so it fails there.
  - `finding 2: no checksum list and a mixed queue: no absent file is created, no list`. The old
    code created three files and a list, so it fails there.
  - `finding 2: no checksum list, labels in the labeling file, others match: labels kept`
    (coverage; this also passed on the old code).
  - `finding 2: no checksum list and only a labeled labeling file: nothing staged`. The old code
    created four files and a list, so it fails there.

## Finding 3 (Minor): exists-then-write race. APPLIED
- Change: the new functions `QueueStaging.copyNew` (`Files.copy` without `REPLACE_EXISTING`,
  catching `FileAlreadyExistsException`) and `QueueStaging.writeNew` (`CREATE_NEW`, same catch)
  replace the `exists` check at old line 94 and old line 107. If the target exists, or a racing
  writer creates it first, nothing is written, and the digests decide `Identical` or
  `KeptDiffers` instead of aborting the run.
- Test: `finding 3: copyNew and writeNew never write an existing file; digests decide`. It covers
  an existing identical target, an existing differing target that is kept, and a new target. The
  race itself cannot be reproduced deterministically without a hook. The test covers the state a
  race leaves behind, an existing target at write time, where the old code threw. It does not
  compile against the old code, because the two functions are new.

## Finding 5 (Minor): evidence folder overlapping `runRoot/review-queue`. APPLIED
- Change (`DecisionPipeline.run`): right after the run root is computed and before any write,
  `evidenceOverlapsQueue(evidenceDir, runRoot/review-queue)` is checked. It compares path
  components after resolving symbolic links in the existing part of each path. If the evidence
  folder is the queue folder, sits inside it, or contains it, the run logs the reason and returns
  exit code 7. The run's real arguments (`--out-dir target/er-phase05`,
  `--evidence-dir target/phase-05-evidence`) do not overlap.
- Test: `finding 5: an evidence folder overlapping the run's review-queue folder is refused`. It
  writes labels into a fixture run's `review-queue` labeling file, then calls `run` with four
  evidence folders: the queue folder, a folder inside it, the run root, and the out folder. Each
  call returns 7, the labels and every file under the out folder are byte-identical, and nothing
  was created. On the old code the first call returns 0 and `QueueStaging.write` overwrites the
  labels, so the test fails there.

## Finding 7 (Minor): `Inspect --compare` reported UNCHANGED with no decisions. APPLIED
- Change (`Inspect.compareDecisions`, a read-only tool): a set is compared only when
  `decisions/<set>` exists on both sides and at least one side holds a record. Otherwise the set
  is reported as `MISSING` (with which side) or `EMPTY`, and the verdict is
  `INCOMPLETE (missing or empty: ...)` with result false (exit 1 from `main`), never `UNCHANGED`.
  The earlier comparison in `repair-decision-comparison.txt` had records in all four sets, so it
  would still read UNCHANGED.
- Test: `finding 7: compareDecisions reports MISSING and EMPTY sets instead of UNCHANGED`. It
  checks empty runs (4 MISSING, INCOMPLETE), one empty set (EMPTY, INCOMPLETE), four equal sets
  (UNCHANGED), and one changed set (CHANGED). The old code returned UNCHANGED and true for the
  empty runs, so the test fails there.

## Finding 4 (Minor, test-only): label-isolation bytecode scan bypasses. APPLIED
`LabelIsolationSuite` (rules object and tests) and `probe/LabelLeakProbe.scala` changed. No main
file changed for this finding.
- (ii) Other queue-path accessors. Writer classes that name a queue file, a label column, or a
  queue-name accessor are now marked tainted. This is computed from the compiled output:
  `QueueStaging$`, `ReviewQueue$`, and `LabelingTemplate$`. A non-writer may use only the members
  listed in `WriterApi` (plus their `$default$N` getters). Any new accessor, such as a
  hypothetical `ReviewQueue.labelingPath`, is reported until someone reviews it and adds it to the
  list. Probe `viaOtherAccessor` (`ReviewQueue.DecisionColumns`, standing in for such an accessor)
  is reported with the context and not reported by the old rule set.
- (iii) Reads through helpers. A fixed-point pass over the main output marks every class that
  reads directly, or that calls a member of a reading class other than a content-free one, as a
  reader. Writers may call no member of a reader except `ContentFreeHelperMembers`
  (`Digest.sha256File`/`sha256Bytes`, which return only a digest, and `Tsv.row`/`clean`). The
  read APIs now also include `Files.copy(Path, OutputStream)` (matched by descriptor),
  `InputStream.read`/`readAllBytes`/`readNBytes`/`transferTo`, `getResourceAsStream`, and
  `AsynchronousFileChannel`. Probes `viaHelper` (`Inspect.conflictParts`) and `viaStreamCopy` are
  reported for a writer, and `viaDigest` is allowed.
- (iv) More reflection. The scan now reports `forName`, `loadClass`, `findClass`, and
  `findSystemClass` on any owner (covering `URLClassLoader.loadClass`), every
  `MethodHandles.Lookup` `find*` (including `findVarHandle` and `findGetter`) and `unreflect*`,
  `Class.getMethod`/`getDeclaredMethod`/`getConstructor`/`getDeclaredConstructor`,
  `java.util.ServiceLoader`, and `scala.reflect.Selectable`. Probes `viaUrlLoader`, `viaLookup`,
  `viaServiceLoader`, and `viaSelectable` are all reported. Before the change, a byte search of the
  compiled main classes found none of these names, apart from `getResourceAsStream` in two
  non-writer classes, where reads are allowed.
- (vi) Classes outside `scholarchain/er/`. `mainClasses(root)` walks the whole main output
  directory except `scholarchain/er/eval/`. The test places a copy of the probe class at
  `other/pkg/Leak.class` and an eval-path copy in a temp output. It finds exactly the first, and
  that class has violations. The old walk started at `scholarchain/er/`, so it found neither.
- **Open, documented in the suite (not closable by a bytecode scan):** (i) a labeling-file path
  supplied at run time, and (v) a label read by column index or by a column name built at run
  time. The real fix is to move `eval` into its own sbt project. That is a recommendation to
  build-engineer only, and the build was not changed.
- New tests: `finding 4: the scan context marks the tainted writers and the reading helpers`,
  `finding 4 (ii) ...`, `finding 4 (iii) ...`, `finding 4 (iv) ...`, and `finding 4 (vi) ...`.
  The M4 tests now run with the context, and the compiled main classes pass them.

## Finding 9 (Minor, test-only): pipeline-level M3 test and a known-open test for finding 1. APPLIED
- A new fixture (`DecisionPipelineSuite.conflictFixture`) has one blocking ORCID group (kind B)
  over four OpenAlex mentions in two parts (OpenAlex A1 and A2). It also has an OpenAlex `A9`
  exact-match group that links the two part representatives (the bypass), and one candidate
  between the two non-representatives. The fixture runs the whole pipeline (exit 0).
- `finding 9 (M3, pipeline): a candidate across bypassed conflict parts is CONFLICT` passes. The
  candidate is CONFLICT on `path:exact-id` with reason `exact-group-identifier-disagreement`, it is
  not ACCEPTED, the representatives' exact-stage CONFLICT is written, the conflict report has
  `"bypassedByTransitivity":true`, and the run report has `conflictBypassedByTransitivity` = 1.
- `known open: finding 1: no record pair is both ACCEPTED and CONFLICT` is marked munit `.fail`
  and carries a comment that points to finding 1 as an open major issue. Today the representative
  pair is both ACCEPTED (A9 group) and CONFLICT (ORCID group), so the assertion fails as expected.
  Once finding 1 is fixed the test passes, munit reports it, and `.fail` must be removed. The test
  documents the gap and does not endorse it. If the fixture itself broke, the M3 test above would
  fail too, so `.fail` cannot hide a broken fixture.
- The absent-checksum and mixed-queue tests are the finding 2 tests above.

## Finding 6 (Minor, documentation): APPLIED (comment only)
`ConstrainedClustering.scala`, at the `decisionCannotLink` branch of `blockedBy` (formerly lines
186-189), has a new comment. It says the exact-conflict part cannot-links share the
`decisionCannotLink` switch, so a policy with that switch off also disables the M1 protection. It
also says greedy union-find is not strictly monotonic under added constraints. Neither happened in
this run: er-policy-v2 sets `decisionCannotLink: true`,
`unionsBlocked.exact-conflict-parts-held-apart` is 0 for both kinds (`run-report-repair.json`
lines 181 and 209), and the clusters were byte-identical before and after M1 (repair-03.md).

## Not applied, by human decision
- **Finding 1 (Major): OPEN, deferred.** `DecisionPipeline.scala` (exact-pair loop, reviewer's
  lines 505-525) and `ExactIdResolution.scala` (205-221 and 296-308). ACCEPTED exact pairs from
  other identifier groups are written without a `conflictBetween` check. So one record pair across
  the parts of a blocking conflict group can be both ACCEPTED and CONFLICT. The M3 fix covers only
  candidate pairs. In this run 0 pairs are affected (`conflictBypassedByTransitivity` = 0,
  `run-report.json:219`). The fix changes decision logic, so it was deferred. The `.fail` test
  above pins it. Also added to limitations.md.
- **Finding 8: limitation.** The `reason` in `cluster-blocked-accepts.tsv`
  (`publisher-doi-differs`) is inferred from the pair's own primary DOIs
  (`DecisionPipeline.clusterBlockedAccepts`, reviewer's lines 154-188). It is not the
  `BlockReason` that actually refused the union. A cluster-level attribute, from another member,
  or a decision cannot-link may be the real cause. Added to limitations.md.

## Also recorded
- **Finding 10 (applied by test-engineer in `tests/`, test-only).** Changed files:
  `tests/src/test/scala/scholarchain/tests/hadoop/Harness.scala` and `ScratchKeepSuite.scala`.
  `AdversarialSuite` now keeps its scratch folder when a `beforeEach`, `afterEach`, or per-test
  fixture hook fails, and on a munit timeout, which was verified to reach the body transform. The
  new final hooks are `beforeEachTest`, `afterEachTest`, and `suiteFixtures`. `ScratchKeepSuite`
  has 9 tests (5 new). `testOnly ScratchKeepSuite` plus `ScannerCapAndSurrogateSuite` passed
  30/30, and the scratch folder was empty afterwards. A failure in `beforeAll` is still not
  recorded. (Reported by test-engineer through the orchestrator. Not rerun here.)
- **Reviewer's check results:** (a) FAIL (narrow); (b) FAIL (finding 1); (c) PASS; (d) probe
  cases PASS, general FAIL (finding 4); (e) PASS; (f) PASS.
- **Ownership flag:** the copies in `docs/agent-runs/phase-05/` are in an unowned path
  (docs/agents.md section 2.2). The human put them there. No agent wrote them, and this repair did
  not touch them. If they are meant to mirror this folder, they do not include this file or the
  limitations.md change.

## Commands and exit codes (this repair)
1. `sbt -batch entityResolution/scalafmt entityResolution/Test/scalafmt entityResolution/It/scalafmt`: exit 0 (1 + 2 files reformatted).
2. `sbt -batch entityResolution/test`: exit 0, `Passed: Total 149, Failed 0, Errors 0, Passed 149` (134 before + 15 new: 10 in `DecisionPipelineSuite`, now 28; 5 in `LabelIsolationSuite`, now 13). No compiler warnings were printed.
3. `shasum -a 256 -c review-queue-v1-checksums.txt` in this folder, and in `target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0/review-queue/`: exit 0, all 5 files OK in both places (output below).
4. `shasum -a 256` of the policy files and the checksum list: unchanged (output below).
- Refused by the fence and not retried in another form: (a) `find ... | xargs -0 javap -v -p` (javap is not in the allowlist), used to list constant pools; `grep -a` over the class files was used instead; (b) a `python3` heredoc edit containing backticks ("substitution not permitted"), replaced by the Edit tool; (c) a shell `for` loop with `$(...)` over grep, replaced by one `grep -oa` call.

## Decisions, queue, and policy unchanged
```
$ cd modules/entity-resolution/target/phase-05-evidence && shasum -a 256 -c review-queue-v1-checksums.txt
review-queue-v1-labeling.tsv: OK
review-queue-v1-decisions.tsv: OK
review-queue-v1-strata.tsv: OK
review-queue-v1-manifest.json: OK
review-queue-v1-labeling-guide.md: OK
exit=0
$ shasum -a 256 er-policy-v2.json review-queue-v1-checksums.txt POLICY-CHANGELOG.md \
    ../../src/main/resources/er-policy/er-policy-v2.json ../../src/main/resources/er-policy/POLICY-CHANGELOG.md
ee320bd232b8d99487b2f6ed3b9bdd2eb459dc04400e7054f59341f790d64e5e  er-policy-v2.json
6e410de9a6fa7017db0c9f45c618851a0276759a7fce9ea23d8aad5d03e0b83a  review-queue-v1-checksums.txt
94748a31968679057b0d274b790fdf99000cc0a96a743034b5fcf77f137be1eb  POLICY-CHANGELOG.md
ee320bd232b8d99487b2f6ed3b9bdd2eb459dc04400e7054f59341f790d64e5e  ../../src/main/resources/er-policy/er-policy-v2.json
94748a31968679057b0d274b790fdf99000cc0a96a743034b5fcf77f137be1eb  ../../src/main/resources/er-policy/POLICY-CHANGELOG.md
$ cd target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0/review-queue && shasum -a 256 -c review-queue-v1-checksums.txt
(5 x OK), exit=0; checksum list sha256 6e410de9a6fa7017db0c9f45c618851a0276759a7fce9ea23d8aad5d03e0b83a
```
The hashes match the ones taken before any edit in this repair, and the pinned
`sha256:ee320bd2...64e5e`. The decision outputs were not regenerated. The changed production code
affects only evidence staging (whose path for an existing, matching checksum list is unchanged),
a refusal for overlapping folders that the real arguments never trigger, a read-only inspection
tool, and a comment. The decision sets under `target/er-phase05` and `target/er-phase05-repair`
were not touched.

## Verification
sbt check exit 0 in 689 s: core 543, hadoop 361, entity-resolution 149, tests/ 186.

## Owners
entity-resolution-engineer (findings 2, 3, 4, 5, 6, 7, 9; this note). test-engineer (finding 10, in
`tests/`).
