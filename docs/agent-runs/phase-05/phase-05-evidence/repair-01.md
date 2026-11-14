# Repair 01: M2, a rerun could overwrite a human-labelled queue file

## Finding
`DecisionPipeline.scala` (former lines 1107-1123) copied the five queue files into the evidence
folder with `REPLACE_EXISTING` whenever the stored checksum list matched the run's queue. After a
human filled in labels, the checksum list on disk still matched the regenerated queue, so an
identical rerun replaced the labelled `review-queue-v1-labeling.tsv` with the blank template.

## Change
- New `modules/entity-resolution/src/main/scala/scholarchain/er/pipeline/QueueStaging.scala` writes
  the queue and stages it into the evidence folder, and nothing else:
  - If the evidence checksum list exists and differs, nothing is copied (as before).
  - Each queue file is copied only when it is absent (`Files.copy` without `REPLACE_EXISTING`).
  - An existing file is never written. If its SHA-256 equals the new file's, it is left alone.
    If it differs, it is kept and the log line gives both digests (`... differs from this
    run's <file> (evidence sha256 X, run sha256 Y); the existing file is kept, not overwritten`).
  - The checksum list is written only when absent.
  - Per-file outcomes are counted as `review/evidence-copy/<outcome>`.
- New `modules/entity-resolution/src/main/scala/scholarchain/er/io/Digest.scala`, holding SHA-256
  helpers. `DecisionPipeline.sha256File` now delegates to it.
- `DecisionPipeline` no longer names any queue file. It passes bytes to `QueueStaging.write`. The
  manifest's last two fields (`labelingTemplateColumns`, `note`) are now appended by
  `QueueStaging`, in the same order and with the same text, so the bytes are unchanged (verified
  below). The tests now refer to `QueueStaging.QueueFiles` and `QueueStaging.QueueChecksums`
  instead of the `DecisionPipeline` copies. This renames a reference only and drops no
  assertion.

## Tests
`DecisionPipelineSuite`:
- `M2: a human-labeled queue file in the evidence folder survives an identical rerun`: runs the
  fixture pipeline, writes a label into the evidence labeling file, reruns with identical inputs,
  then asserts that the labelled bytes survive, the other four files and the checksum list are
  unchanged, and a "kept" log line names the labeling file.
- `M2: freezeInto creates absent files, leaves identical ones, keeps differing ones`: a unit test
  of `QueueStaging.freezeInto`.
- The existing `a frozen queue in the evidence folder is never overwritten by a different queue`
  test is unchanged and passes.

Fails without the change: with the old `REPLACE_EXISTING` copy temporarily restored in the
differing-file branch, `sbt -batch "entityResolution/testOnly scholarchain.er.DecisionPipelineSuite
-- *M2*"` exited 1, with both M2 tests failing (`DecisionPipelineSuite.scala:616`, labelled bytes
replaced, and `:633`). With the change, exit 0.

## Decisions and queue unchanged
See "Rerun comparison" below. It is shared by all repair notes.

## Rerun comparison (shared by repair-01 to repair-08)
- Before any edit, `shasum -a 256 -c outputs-sha256.txt` in
  `target/er-phase05/er-run/run=2d15ada20e845d426f38ea57231e7ad0/` gave 67/67 OK
  (`repair-baseline-verify.txt`).
- Rerun on the final code: same run2 input, NEW output directory
  `target/er-phase05-repair`, evidence staged to `target/er-phase05-repair/evidence-staging`
  (so neither the existing run nor this folder was touched), same `--git-commit 48c342e6…`,
  `--git-dirty true`, `--decided-at 2026-11-06T16:00:00Z`, `--parallelism 8`. The LLM cache was
  seeded with a byte-identical copy of the original run's cache (sha256 d9237c6a…79e7). Exit 0,
  515.0 s, same run ID `run:2d15ada20e845d426f38ea57231e7ad0`, same set counts (accepted
  2,797,769, rejected 6,082,201, unresolved 523,886, conflict 3,117).
- Byte check of the new run against `outputs-sha256.txt` (`repair-rerun-vs-baseline-sha256.txt`):
  19 OK and 48 differing.
  - OK: all six review-queue files, including the checksum list; `researcher-clusters.tsv.gz`;
    `work-clusters.tsv.gz`; the conflict report; and all metrics except the two below.
  - Differing: every decision part file and every `_provenance.json`, plus `run-report.json` and
    `counters.tsv`. The decision files differ because each decision embeds a `provenance` whose
    output URI names the output directory (`er-phase05` vs `er-phase05-repair`). The sidecar diff
    shows the same path difference.
- Record-level comparison (`repair-decision-comparison.txt`): `Inspect --compare-a <old run>
  --compare-b <new run>`. Each decision line is parsed as JSON, `decidedAt` and `provenance` are
  removed, and the keys are sorted. Every other field is kept (decision ID, source and target IDs,
  features, outcome, confidence, reason codes, rules fired, policy and model version, run ID,
  schema version). Each set is compared as a multiset digest: the record count plus the sum,
  modulo 2^256, of each record's SHA-256. All four sets are equal:
  - accepted `2797769:7287340b…cddf8`
  - rejected `6082201:f9445c65…c8a8`
  - unresolved `523886:483ed55f…6394`
  - conflict `3117:c29c9868…ed26`
  - Result: `[compare] decision sets UNCHANGED`, exit 0.
- Frozen queue in this folder after all work: labeling 1aaff14a…bf87, decisions efbca51e…48fe,
  strata 16219308…3773, manifest 59f7df23…348a, guide 7ec99bc7…3cbfc. All five equal the pinned
  values. The `er-policy-v2.json` sha256 is ee320bd2…64e5e (unchanged).
- Report and counter differences, all expected:
  - `run-report.json` adds `sameRecordRepresentativePairs: 0`,
    `exactConflictGroupsHeldApart`/`exactConflictPartCannotLinks` (researcher 4/68, work 0/0),
    `unionsBlocked.exact-conflict-parts-held-apart: 0`, `clusterBlockedAccepts` (24), plus
    `outputDir` and `elapsedSeconds`.
  - `counters.tsv` adds `llm/cache-hits 2000`, because the seeded cache answered the 2,000 band
    calls. The cache entries are the original run's, and the decision records are equal, as shown
    above.
