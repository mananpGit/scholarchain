# Phase 3 post-polish review (code-reviewer, read-only)

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Read-only review of the final Phase 3 tree after the polish round. It covers repair items 1–8, polish items N1–N3, the original checks 9–19, and evidence and scope items 20–22.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only; no shell; the GitHub MCP server failed to connect and was not needed)
TEST RESULTS: The reviewer did not run any tests. It read the saved outputs, which the orchestrator says are newer than all the source they cover:
- `docs/agent-runs/phase-03/sbt-check-final.txt:56` shows "Passed: Total 319, Failed 0, Errors 0".
- `docs/agent-runs/phase-03/dataset-tests-final.txt:100-102` shows "Ran 80 tests … OK".
VALIDATION RESULTS: Every item was checked by reading the files. The reviewer could not recompute any SHA-256 digest.
ASSUMPTIONS: The orchestrator's `git status` and `find -newer` results are facts. `datasets/raw/` is local-only and git-ignored.
RISKS: Golden digests and the claim that "no other manifest value changed" can only be checked against the current tree, because the files are untracked and there is no git history to diff against. One new minor finding is described below (N7).
MANUAL ACTION REQUIRED: The human should decide whether N7 is fixed now or accepted. They should also note that `commit.txt` and `prompt.md` in `docs/agent-runs/phase-03/` are still empty (accepted N6).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: The orchestrator commits Phase 3 after human sign-off. If N7 is to be fixed, dataset-engineer fixes it and the dataset tests are rerun and saved.

Orchestrator evidence supplied to the reviewer:
- `git status --porcelain -uall` file list. No path is outside the allowed set.
- `sbt-check-final.txt` and `dataset-tests-final.txt` were rewritten at 13:43. `find -newer` found no source newer than either file.

## 1. Scope reviewed
The reviewer covered the working tree, not a commit range:
- `datasets/**`, `modules/core/**`, `build.sbt`, `project/VersionLedger.scala`, `.gitignore`.
- The am-2 constitutional files and `docs/agent-runs/phase-03/*`.
- `docs/course/course-spec.md`, used as the reference only.

## 2. Verdict
**APPROVE.** All three polish findings (N1–N3) are fixed and covered by tests that pass in the saved output. Every earlier repair and check still holds. The one new finding (N7) is minor, predates this round, and does not affect the documented ROR command, which passes `--expect-md5`. The reviewer did not run the tests; they are verified only from the saved output files.

## 3. Findings

| # | Severity | Path:line | Issue | Owner |
|---|---|---|---|---|
| N7 | minor | `datasets/scripts/fetch_ror.py:123-132` | The `--full` path does not check the GET status, and does not check that `len(body) == size`. `dslib.http_get` returns 4xx bodies rather than raising (`dslib.py:131-148`). So without `--expect-md5`, an error page or short body would be saved as the write-once dump, and later runs would skip it (`:120-122`). By comparison, dblp always checks MD5 and checks the received size (`fetch_dblp.py:210-211, 219`). The documented command (`dataset-manifest.yaml:750`) passes `--expect-md5`, which writes nothing on a mismatch, so the risk only applies when that flag is left out. Suggested fix: require `status == 200` and `len(body) == size`, or make `--expect-md5` mandatory with `--full`. | dataset-engineer |

## 4. Verification

### A2. Polish round

**N1: VERIFIED fixed.**
- **Size check:** `fetch_ror.py:64-81` adds `server_content_length`. It raises `dslib.FetchError` when the size is:
  - missing (`:72-73`),
  - not plain ASCII digits (`:75-77`, which rejects signs, decimals, hex, units, empty values and non-ASCII digits),
  - zero (`:79-80`).
- **Order in `main`:** `main` catches that error and returns 2 (`:111-115`). This happens before `raw_is_current` (`:120`) and `http_get` (`:123`). The `--confirm-bytes` ≤ 0 check and the 64 MiB cap come before any network access (`:99-105`).
- **Not weaker than dblp on the size guard:** ROR refuses any unknown size outright. dblp allows an unknown size only with an explicit cap (`fetch_dblp.py:87-91`).
- **Tests:** `RorFullDownloadGuardTests` is at `test_datasets.py:937-1001`. It redirects `RAW_DIR` through `_TmpRaw` (`:626-637`) and mocks `http_head`, `http_get`, `urlopen` and `log`.
  - Each test asserts HEAD was called once and `urlopen` was not called (`:953-954`).
  - The parser test is at `:961-972`.
  - The missing and non-numeric cases each assert exit code 2, `get.assert_not_called()`, the exact log text, no files and no `.partial` (`:974-992`, `_assert_nothing_written` at `:957-959`).
  - The positive control writes the file and passes `raw_is_current` (`:994-1001`).
  - The zero case is covered only at parser level (`:971-972`). `main` uses the same function, so that is enough.
  - All four tests pass at `dataset-tests-final.txt:78-82`.
- See N7 for the separate post-download gap.

**N2: VERIFIED.**
- `dataset-manifest.yaml:114` adds `dtd_url_status: "unverified (value copied from the DROPS snapshot page; … no repo file backs it)"`.
- `schemas/dblp.md:7-9` carries the same **unverified** label.
- "No other manifest value changed": UNVERIFIED by diff, because the file is untracked. The values cited in the earlier review are unchanged where the reviewer checked them: `:750`, `:801-803`, `:541`.
- `samples-build.json:2,6,8` pins only `dslib_sha256`, `samples_sha256sums_sha256` and `script_sha256` (build_samples.py). The test checks exactly these three (`test_datasets.py:684-695`), so a manifest edit does not require a rebuild. It passes at `dataset-tests-final.txt:69`.

**N3: VERIFIED fixed.**
- The new test is at `ResearcherMetricsSuite.scala:209-266`.
- It would fail on a shared-prefix fixture in four ways:
  - A trailing `/` fails `:218`.
  - Any value not ending in `/res-<hex>.jsonl` fails `:219` and `:263`.
  - A pointer shared by two researchers, or by two windows, fails the distinctness check at `:254` and the prefix check at `:255-259`.
  - The golden must equal the fixture value (`:231`).
- The helpers are at `Fixtures.scala:42-58` and are test-only.
- The goldens are unchanged from the values cited earlier:
  - `golden/ResearcherMetrics.json` contains `…/window=2018-2020/res-9d92d17d3c8081576f9c015f20973c6c.jsonl`.
  - `golden/GraphEdge.json` contains `…/edge-a34df29613d270b15d5d96c57269c387.jsonl`.
- `ResearcherMetricsSuite` now runs 16 tests with 0 failed (`sbt-check-final.txt:28`), up from 15.

### A. Repair-round findings

1. **F2: VERIFIED.** `dataset-manifest.yaml:2-3` names the correct path. A repo-wide grep for `manifest.yaml` not preceded by `dataset-` (excluding `target/`) returns 0 hits. All 22 `manifest.yaml` hits are `dataset-manifest.yaml`.
2. **F3: VERIFIED.** `dump_filename` is at `fetch_ror.py:48-61`. The target is `RAW_DIR/ror/dumps/<name>` (`:119`). Overwrites are refused by `dslib.write_raw_once` (`dslib.py:180-188`). Tests are at `test_datasets.py:911-934` and pass at `dataset-tests-final.txt:75-77`.
3. **F4: VERIFIED.**
   - dblp: `fetch_dblp.py:141-146` (rejects values ≤ 0), `:71-97` (cap rules), `:100-118` (streaming stops past the cap), `:212-218` (partial file deleted).
   - ROR: `fetch_ror.py:99-115`.
   - Tests: `test_datasets.py:574` (subprocess, both scripts), `:815-908` (dblp) and `:937-1001` (ROR), all `ok`.
4. **F5: VERIFIED and unchanged since the last review.** `SchemaVersionSuite.scala:186-198` matches the exact `DecodeFailure` message. The PairCanonicalization, `Wire.structural` and `ValidationSuite` anchors are as in the earlier report.
5. **F6: VERIFIED for the recorded commands. Digests UNVERIFIED** because the reviewer cannot run `shasum`. No golden ID changed this round: the edge `a34df296…` and researcher `9d92d17d…` values are the same as before.
6. **F7: VERIFIED.** `test_datasets.py:677-695` checks the build record against the current files and passes.
7. **F9 and supportingWorksUri: VERIFIED.**
   - The scaladoc is at `Bibliographic.scala:548` and `SchemaVersions.scala:89`.
   - The goldens are as shown under N3.
   - `CoauthorEdgeSuite.scala:214` ("supportingWorksUri is a per-edge pointer…") would fail on a shared prefix. The `maximumTeamWorksUri` equivalent is now covered by N3.
8. **MatchDecision and the edge-ID deviation: VERIFIED and unchanged.** Covered by `CoauthorEdgeSuite.scala:174` ("…and no source evidence") and the `StableIds.graphEdgeId` scaladoc. The deviation was accepted.

### B. Original checks

9. **PASS.** `dtd_url` is now labelled unverified (N2). The ROR md5 is labelled "not yet verified locally" (`:801-803`), and the Crossref checksums are labelled "unverified" (`:541`). F8 was accepted.
10. **PASS.** `REQUIRED_DATASET_FIELDS` (`test_datasets.py:63`), `test_required_fields` (`:141`) and `test_portfolio_consistent` (`:203`) all pass (`dataset-tests-final.txt:45, 48`).
11. **PASS, unchanged.** The StableIdSuite, CoauthorEdgeSuite and PairCanonicalizationSuite anchors are as in the earlier report.
12. **PASS, unchanged.** The suites pass: ValidationSuite 46/0, SchemaVersionSuite 12/0, PairCanonicalizationSuite 11/0, StableIdSuite 52/0 (`sbt-check-final.txt:34,49,52,37`).
13. **PASS.** dblp is bounded by default (`fetch_dblp.py:152-155`). ROR `--full` needs a URL, a positive `--confirm-bytes` of at most 64 MiB, and a confirmed server size (`fetch_ror.py:95-118`). The ID mode has a hard cap of 100 (`:140-142`). Raw files are write-once (`dslib.py:180-188`). Integrity gap: see N7.
14. **PASS.** A repo-wide grep (excluding `target/`) for email addresses, `AKIA…`, `ghp_…` and `sk-…` returns 0 hits.
15. **PASS.** N1 and N3 now have tests. N5 was accepted.
16. **PASS, unchanged.** ResearcherMetricsSuite 16/0 and GraphModelSuite 13/0.
17. **PASS, unchanged.** SchemaVersionSuite 12/0.
18. **PASS.** `VersionLedger.scala:216-222` matches the ISO pattern anchored at both ends, after removing the quotes. In `:230` only ivy-pattern matches are exempt, each judged on its own. The self-test passes (`sbt-check-final.txt:9`).
19. **PASS.** All of these agree with each other:
    - `CLAUDE.md:14`
    - `docs/agents.md:5,20,21,23,44`
    - `domain-engineer.md:14`
    - `entity-resolution-engineer.md:17,30,68`
    - `hadoop-engineer.md:17`
    - `dataset-engineer.md:3,13,17`
    - `run-pipeline.md:22,25`

    No stale manifest path remains.

### C. Evidence and scope

20. **VERIFIED.**
    - `sbt-check-final.txt`:
      - `checkModuleBoundaries` passed (`:7`); the ledger self-test (`:9`) and ledger check (`:11`) passed; scalafmt ran (`:13-14`).
      - 12 suites, 319 passed, 0 failed (`:56`).
      - The new ResearcherMetricsSuite test is counted in its 16 total (`:28`). The test name is not printed per test, so the reviewer identified it by the count rising from 15 to 16.
    - `dataset-tests-final.txt`: 80 tests, OK (`:100-102`). The four `RorFullDownloadGuardTests` show `ok` at `:78-82`.
21. **Nothing out of scope.** Every path in the supplied status is inside the allowed set.
22. **Phase 3 gate:**

| Gate item | Result | Evidence |
|---|---|---|
| Every record has provenance | PASS | ValidationSuite (46/0); `dslib.write_raw_once` sidecars; build record pinned (`test_datasets.py:677-695`) |
| Wire-format contract tests pass | PASS | WireContractSuite 81/0 (`sbt-check-final.txt:31`), total `:56` |
| Manifest validation passes | PASS | ManifestCompletenessTests (`dataset-tests-final.txt:38-51`) |
| Sample scripts don't silently fetch large files | PASS | Item 13; `dataset-tests-final.txt:1-22, 78-82, 93, 95` (N7 is an integrity gap, not a size gap) |
| Pair ordering and time-window tests pass | PASS | PairCanonicalizationSuite 11/0 (`:52`), ValidationSuite 46/0 (`:34`) |
| No license, identifier or source invented | PASS | Item 9; `dtd_url` labelled (`dataset-manifest.yaml:114`); F8 accepted |

## 5. Ownership and boundary audit
- No path has two owners:
  - `datasets/**` belongs to dataset-engineer.
  - `modules/core/**` belongs to domain-engineer.
  - `build.sbt`, `.gitignore` and `project/VersionLedger.scala` belong to build-engineer.
  - The am-2 files belong to factory-engineer.
  - `docs/course/**` belongs to documentation-engineer.
  - `docs/agent-runs/**` is unowned (validator warnings accepted).
- The polish-round edits stayed inside their owners' areas: `fetch_ror.py`, `test_datasets.py`, `dataset-manifest.yaml` and `schemas/dblp.md` for dataset-engineer; `Fixtures.scala` and `ResearcherMetricsSuite.scala` for domain-engineer. Who actually made each edit is UNVERIFIED, because the reviewer had no access to git history.
- The boundary check reports all edges allowed (`sbt-check-final.txt:7`).

## 6. Escalations for a human
- N7: decide whether to fix it now (dataset-engineer) or accept it, given that the documented command always passes `--expect-md5`.
- Privacy, unchanged and for awareness only: the samples contain real names and ORCIDs under CC0.
- `commit.txt` and `prompt.md` are still empty (N6, accepted).

APPROVE
