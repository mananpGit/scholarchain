# Repair 11: code-review finding 1 (Major): exact ACCEPTED pairs across blocking conflict parts

## Scope and rule
This is the human's work order. It fixes only finding 1. The fix must not change scoring,
thresholds, rules, clustering logic, or the policy file. If any decision set or cluster file
differed from the v2 run, the change would be reverted. None differed (see below).
`er-policy-v2.json`, `POLICY-CHANGELOG.md`, and the five frozen queue files were not edited. The
existing run folders (`target/er-phase05/`, including the older `run=2ce73daf...`, and
`target/er-phase05-repair/`) were not touched.

## Intended fix (stated before editing)
- **Problem.** `ExactIdResolution` wrote ACCEPTED exact pairs with no `conflictBetween` check.
  Groups are resolved in group-key order, so an ACCEPTED pair from a group that sorts before a
  blocking conflict group cannot see that group's parts. For example, `researcher|openalex|A9`
  sorts before `researcher|orcid|O1`. A record pair across two parts was then written both
  ACCEPTED (from the other group) and CONFLICT (from the conflict group).
- **Fix.** A post-pass in `ExactIdResolution` runs after every group has been resolved, and builds
  the final `pairs` vector. Every ACCEPTED pair that is not a same-record pair is checked with the
  same predicate as `view.conflictBetween`: is the pair held apart by the parts of a blocking
  conflict group? If so, the pair becomes CONFLICT with reason `exact-group-identifier-disagreement`
  and rule `exact-id-conflict-hold-back`. The pipeline's exact-pair loop then adds `path:exact-id`
  and sets confidence to the score, which is exactly what the M3 candidate path does
  (`DecisionEngine`). If the exact stage already wrote a CONFLICT for the same record pair, the
  converted pair is not written a second time. Decision IDs are (source, target, policy, run), so
  a second record would repeat the ID. Either way the pair is written as CONFLICT exactly once.
- **Emission paths covered.** All three ACCEPTED paths feed `pairs`: (1) the star in exact-match
  groups (old `ExactIdResolution` lines 231 and 205-221), (2) the within-part stars of conflict
  groups (old line 255 and 205-221), and (3) the non-blocking between-part ACCEPTED pairs (old
  lines 296-308). The `DecisionPipeline` exact-pair loop (reviewer's lines 505-525) iterates
  `exact.pairs`, so it is covered without a logic change there.
- **Not changed.** The union-find (so `sameCluster` and `bypassedByTransitivity` report as
  before), `blockingParts` (the cluster stage still holds the parts apart), scoring, rules,
  thresholds, the policy, and `DecisionEngine`.

## Diff summary
`git diff --stat -- modules/entity-resolution/src` (4 files, +120 / -8):
- `src/main/scala/scholarchain/er/exact/ExactIdResolution.scala` (+50): the private
  `heldApart(a, b)` and the post-pass that builds `pairs`. Two counters,
  `acceptedHeldBackByConflict` and `acceptedHeldBackAlreadyConflict`.
- `src/main/scala/scholarchain/er/pipeline/DecisionPipeline.scala` (+2): the two counters are
  written as `exact/accepted-held-back-by-conflict` and `exact/accepted-held-back-already-conflict`.
  These are counters only, with no decision logic.
- `src/test/scala/scholarchain/er/DecisionPipelineSuite.scala`: `.fail` removed from
  `known open: finding 1: no record pair is both ACCEPTED and CONFLICT`, with its comment updated.
  The assertion is unchanged, and the M3 pipeline test is unchanged. New test:
  `finding 1 (pipeline): the bypassing exact pair is one CONFLICT decision, counted`.
- `src/test/scala/scholarchain/er/ExactIdResolutionSuite.scala`: three new tests.
  - `... is written as CONFLICT`: the converted pair has the reason, the rule, and the original
    identifier type, and the bypass is still reported.
  - `... is not written twice`: the conflict group's own CONFLICT is kept, and the counters are
    1/1.
  - `no exact pair key is both ACCEPTED and CONFLICT, any link shape`: all six link pairs over
    the four members.

## Pre-fix failure (stash-free; the working tree was never reverted)
Method: the order of work. The test was converted first (only `.fail` removed), and
`DecisionPipelineSuite` was run against the unchanged, pre-fix main source. Only then was the
fix applied. No stash, scratch copy, or revert was needed.
```
$ sbt -batch "entityResolution/testOnly scholarchain.er.DecisionPipelineSuite"      exit 1
==> X scholarchain.er.DecisionPipelineSuite.known open: finding 1: no record pair is both ACCEPTED and CONFLICT
    munit.ComparisonFailException: .../DecisionPipelineSuite.scala:972  values are not the same (expected Nil, obtained one pair)
[error] Failed: Total 28, Failed 1, Errors 0, Passed 27
```
Log: `repair-11-logs/prefix-DecisionPipelineSuite.log`. The M3 pipeline test passed in that run.
The four new tests were written after the fix. Three of them reference the new counters, so they
do not compile against the pre-fix code, and their failure on that code was not executed.

After the fix, `scalafmt` and `testOnly DecisionPipelineSuite ExactIdResolutionSuite
DecisionEngineSuite` gave exit 0, `Passed: Total 67, Failed 0`
(`repair-11-logs/postfix-suites.log`).

## Rerun on run B (new folders only)
```
cp target/er-phase05/llm-cache/adjudications-v1.jsonl target/er-phase05-fix1/llm-cache/   exit 0
  sha256 d9237c6a520ccffd324783a9c703b362c3bc70d68742053da4a3206df76679e7 (both, byte-identical)
sbt -batch -J-Xmx14g "entityResolution/runMain scholarchain.er.pipeline.DecisionPipeline
  --run-dir modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/run2
  --out-dir modules/entity-resolution/target/er-phase05-fix1
  --evidence-dir modules/entity-resolution/target/er-phase05-fix1-evidence
  --git-commit 48c342e6db905853ba4731c20105c6734b41c17a --git-dirty true
  --decided-at 2026-11-06T16:00:00Z --parallelism 8"                    exit 0, done in 587.5 s
  run:2d15ada20e845d426f38ea57231e7ad0; 39101 groups -> 117185 exact pair decisions, 7 conflicts
  accepted=2797769, rejected=6082201, unresolved=523886, conflict=3117
```
All arguments other than the two folders are the v2 run's. The git commit stays 48c342e, as
ordered, although HEAD is now 02cb0bc. Counters: `exact/accepted-held-back-by-conflict` = 0 and
`exact/accepted-held-back-already-conflict` = 0. `diff` of `metrics/counters.tsv` against the v2
run shows only those two new lines and `llm/cache-hits 2000`, which comes from the seeded cache.
`conflict-report/identifier-conflicts.jsonl` is byte-identical
(sha256 3ccc7cf971532156c951c972d564a91199bdc8d64bb40c8521713429da4d02fe on both).
Log: `repair-11-logs/fix1-pipeline.log`.

## Comparison: v2 run vs the fix1 run
```
$ sbt -batch -J-Xmx8g "entityResolution/runMain scholarchain.er.pipeline.Inspect
    --compare-a modules/entity-resolution/target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0
    --compare-b modules/entity-resolution/target/er-phase05-fix1/er-run/run=2d15ada20e845d426f38ea57231e7ad0"   exit 0, 1024 s
accepted:   records 2797769 vs 2797769; canonical multiset equal (2797769:7287340b338125fd095206e5bb021c0654dc5be5fb2197758cb42436446cddf8 both)
rejected:   records 6082201 vs 6082201; canonical multiset equal (6082201:f9445c651b18430bdc72b0337cff016d5d6bcd374334f29104986b9e3134c8a8 both)
unresolved: records 523886 vs 523886;   canonical multiset equal (523886:483ed55f9eafb2911955fbcb7248f243127f081ab257944a699150ff05156394 both)
conflict:   records 3117 vs 3117;       canonical multiset equal (3117:c29c98687ff75282cabb4860afb1a2aeebfe92ea69f5ce33f5dbeecb5f8bed26 both)
[compare] decision sets UNCHANGED
```
The raw-lines multisets differ in all four sets, as in repair-decision-comparison.txt for the
earlier repair rerun. The canonical form drops `decidedAt` and `provenance`, and provenance names
the new output URIs. The canonical digests are identical to those of the earlier repair rerun.
Full output: `repair-11-logs/fix1-decision-comparison.txt`.

Cluster files (sha256, byte-identical):
```
0eecd8fca0a22ead1b2a1198cfe3debed7e3b68e214022923daa37919ef1c59f  er-phase05/.../resolved-entities/work-clusters.tsv.gz
0eecd8fca0a22ead1b2a1198cfe3debed7e3b68e214022923daa37919ef1c59f  er-phase05-fix1/.../resolved-entities/work-clusters.tsv.gz
9dfe3846934e13cf5cb32c29a67cbb2c5be74dbaf45833bf497b666f5b9e42a5  er-phase05/.../resolved-entities/researcher-clusters.tsv.gz
9dfe3846934e13cf5cb32c29a67cbb2c5be74dbaf45833bf497b666f5b9e42a5  er-phase05-fix1/.../resolved-entities/researcher-clusters.tsv.gz
```

## Queue checksums
```
$ cd modules/entity-resolution/target/phase-05-evidence && shasum -a 256 -c review-queue-v1-checksums.txt
review-queue-v1-labeling.tsv: OK
review-queue-v1-decisions.tsv: OK
review-queue-v1-strata.tsv: OK
review-queue-v1-manifest.json: OK
review-queue-v1-labeling-guide.md: OK
exit=0
$ cd modules/entity-resolution/target/er-phase05-fix1/er-run/run=2d15ada20e845d426f38ea57231e7ad0/review-queue && shasum -a 256 -c review-queue-v1-checksums.txt
(same 5 x OK), exit=0; checksum list sha256 6e410de9a6fa7017db0c9f45c618851a0276759a7fce9ea23d8aad5d03e0b83a (equal to this folder's)
```

## Policy hash
```
ee320bd232b8d99487b2f6ed3b9bdd2eb459dc04400e7054f59341f790d64e5e  src/main/resources/er-policy/er-policy-v2.json
ee320bd232b8d99487b2f6ed3b9bdd2eb459dc04400e7054f59341f790d64e5e  target/phase-05-evidence/er-policy-v2.json
ee320bd232b8d99487b2f6ed3b9bdd2eb459dc04400e7054f59341f790d64e5e  target/er-phase05-fix1-evidence/er-policy-v2.json
94748a31968679057b0d274b790fdf99000cc0a96a743034b5fcf77f137be1eb  POLICY-CHANGELOG.md (resource and evidence copy)
```
These hashes were taken before the first edit and again after `sbt check`, and both times they
were the same.

## limitations.md
Item 7 (finding 1) was removed. Old item 8 (finding 8, the inferred `reason` column) is now
item 7. Items 1-6 are unchanged.

## sbt check
```
$ sbt -batch check            exit 0, Total time: 604 s (0:10:04.0)
Passed: Total 543   (core)                       baseline 543
Passed: Total 153   (entity-resolution)          baseline 149 (+4 new finding 1 tests)
Passed: Total 186   (tests/)                     baseline 186
Passed: Total 361   (hadoop)                     baseline 361
```
Each project is identified by its count, in log order. Log: `repair-11-logs/sbt-check.log`. It
ran once, with nothing else running.

## Commands and exit codes (this repair)
1. `shasum -a 256` of the policy files, the changelog, the checksum list, and the LLM cache: exit 0, values as above.
2. `sbt -batch "entityResolution/testOnly scholarchain.er.DecisionPipelineSuite"` (pre-fix, test converted): exit 1, 27/28, only the finding 1 test fails.
3. `sbt -batch entityResolution/scalafmt entityResolution/Test/scalafmt "entityResolution/testOnly ...DecisionPipelineSuite ...ExactIdResolutionSuite ...DecisionEngineSuite"`: exit 0, 67 passed.
4. `mkdir -p` and `cp` of the LLM cache into `target/er-phase05-fix1/llm-cache/`: exit 0, sha256 identical.
5. DecisionPipeline rerun (above): exit 0, 587.5 s.
6. `shasum -a 256` of the cluster files and the queue checks in both folders: exit 0, all equal or OK.
7. `diff` of counters.tsv: exit 1 (3 added lines, as listed). `shasum` of identifier-conflicts.jsonl: equal.
8. Inspect `--compare-a`/`--compare-b`: exit 0, UNCHANGED.
9. `git diff --stat -- modules/entity-resolution/src`: exit 0.
10. `sbt -batch check`: exit 0, 604 s.

Refused by the fence and not retried in that form:
- (a) `python3 -c` to print the agent policy (inspection only; skipped).
- (b) `git -C <repo> status --short` (skipped; no git status was taken).
- (c) `time sbt -batch "entityResolution/testOnly ... -- *finding*1:*"`. The `time` wrapper is
  not allowlisted. The allowlisted `sbt` gate was run without the wrapper and without a test
  filter, and durations are taken from sbt's own `Total time` lines.
- (d) `tail -c ... | od -c` (skipped; the Edit tool was used instead).

## Verification
`sbt check` exit 0 on the final tree (above). This repair made no commit or push, held no review
round, and wrote no `human-gate.md`.

## Owner
entity-resolution-engineer.
