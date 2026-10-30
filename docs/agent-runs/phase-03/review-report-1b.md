# Phase 3 final review (code-reviewer, read-only)

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Read-only re-review of the final Phase 3 tree in /Users/mananpatel/CS441/scholarchain. It covers repair items 1–8, the original checks 9–19, and evidence and scope items 20–22.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only; no shell; the GitHub MCP server failed to connect and was not needed)
TEST RESULTS: The reviewer did not run any tests. It read the saved outputs. `docs/agent-runs/phase-03/sbt-check-final.txt:56` shows "Passed: Total 318, Failed 0, Errors 0". `docs/agent-runs/phase-03/dataset-tests-final.txt:95-97` shows "Ran 76 tests … OK". Per the orchestrator, both files are newer than all the source they cover.
VALIDATION RESULTS: Every item was checked by reading the files. The reviewer recomputed the length prefixes of the golden-ID inputs by hand. It could not recompute any SHA-256 digest.
ASSUMPTIONS: The orchestrator's `git status` and staleness `find` results are facts. Raw files under `datasets/raw/` exist only on this machine (they are git-ignored).
RISKS: Golden digests rest on recorded `shasum` output that the reviewer could not re-run. Nothing in the tree shows earlier golden values, so "not edited" can only be checked through internal consistency.
MANUAL ACTION REQUIRED: The human should decide whether `upstream_schema.dtd_url` falls under the existing F8 acceptance (N2). They should also note that `commit.txt` and `prompt.md` in `docs/agent-runs/phase-03/` are empty.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: dataset-engineer fixes N1 (and N2 if not accepted). domain-engineer fixes N3. Then rerun `sbt check` and `python3 -I datasets/tests/test_datasets.py` and keep the output.

Orchestrator evidence supplied to the reviewer:
- `git status --porcelain -uall` file list.
- `find ... -newer` showed no source file newer than `sbt-check-final.txt` or `dataset-tests-final.txt`.
- Earlier report: `/private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/bd6ae6ff-fff8-40cc-8741-a8a81a2b4d3b/scratchpad/phase03-code-review.md`.

## 1. Scope reviewed
Working tree, not a commit range: `datasets/**`, `modules/core/**`, `build.sbt`, `project/VersionLedger.scala`, `.gitignore`, the am-2 constitutional files and `docs/agent-runs/phase-03/*`. `docs/course/course-spec.md` was used as the reference for the course table and manifest requirements.

## 2. Verdict
**REQUEST_CHANGES.** All findings are minor and there are no blockers. The evidence files show 318 core tests and 76 dataset tests passing. The reviewer did not run the tests.

## 3. Findings

| # | Severity | Path:line | Issue | Owner |
|---|---|---|---|---|
| N1 | minor | `datasets/scripts/fetch_ror.py:91-94`; `datasets/tests/test_datasets.py` (no matching test) | Item 3 requires tests for each guard. When `--full` gets no Content-Length, ROR refuses because `int(...get("content-length","-1"))` gives -1, which is never equal to a positive `--confirm-bytes`. That behaviour is correct but untested: no test drives `fetch_ror.main` with a mocked `http_head`. The only `http_head` mock is for dblp (`test_datasets.py:871`). A non-integer Content-Length also raises an uncaught `ValueError` (safe, because nothing downloads, but untyped). | dataset-engineer |
| N2 | minor | `datasets/dataset-manifest.yaml:113-114` (also `datasets/schemas/dblp.md:7-8`) | `upstream_schema.dtd_url` is backed only by a reference to the DROPS page "fetched 2026-10-28". No repo file stores it, and it is not labelled unverified; the note says only that the DTD is not downloaded. The DTD file name `dblp-2023-06-28.dtd` is backed by the prefix DOCTYPE (`build_samples.py:158`, sample). The DOI URL is not. This is the same kind of evidence as the accepted F8. Either label it unverified or the human extends F8 to cover it. | dataset-engineer |
| N3 | minor | `modules/core/src/test/scala/scholarchain/core/ResearcherMetricsSuite.scala:209-213`; `Fixtures.scala:42-46` | Nothing checks that `maximumTeamWorksUri` is per researcher, unlike the edge equivalent at `CoauthorEdgeSuite.scala:214-260`. `ResearcherMetricsSuite:213` compares the URI with the same fixture constant. Only the golden pin in `golden/ResearcherMetrics.json` would catch a shared prefix, and changing the fixture and golden together would pass. | domain-engineer |
| N4 | info | `datasets/scripts/fetch_dblp.py:219-221` | After an MD5 mismatch, the full-size `.partial` file is deliberately left in git-ignored `datasets/raw/`. It is not an overwrite of raw data, and a rerun replaces it. | dataset-engineer |
| N5 | info | `modules/core/src/test/scala/scholarchain/core/ValidationSuite.scala:58` | `assert(Wire.decode[WorkRecord](seqNull).isLeft)` would still pass if decoding failed for an unrelated reason. This predates the review and is not one of the F5 sites. | domain-engineer |
| N6 | info | `docs/agent-runs/phase-03/commit.txt`, `prompt.md` | Both files are empty, so the evidence set is incomplete. The path is unowned. | human / orchestrator |

## 4. Verification by item

### A. Repair-round findings

**1. F2: VERIFIED fixed.** `dataset-manifest.yaml:2-3` now names `datasets/dataset-manifest.yaml` "as named in docs/agents.md (… ratified am-2)". Repo-wide greps for `[^-]manifest\.yaml` and `(^|/)manifest\.yaml` return 0 hits. `validate-agents.sh:192` and `docs/agents.md:5,21,44` are correct.

**2. F3: VERIFIED fixed.**
- `fetch_ror.py:43-61`: `dump_filename` drops trailing `content` and `download` segments and requires a safe `*.zip` name.
- `fetch_ror.py:87`: the name is derived before any network access. `fetch_ror.py:95` uses it for the target path.
- Overwrites are still refused: `dslib.write_raw_once` at `dslib.py:180-188` raises `RawImmutableError`.
- Tests: `test_datasets.py:911-934`, including a cross-check against the manifest's `bulk_release.file` at `dataset-manifest.yaml:799`. Passing at `dataset-tests-final.txt:75-77`.

**3. F4: VERIFIED for dblp; ROR code is correct but its unknown-size path is untested (N1).**
- dblp:
  - `fetch_dblp.py:141-146` rejects `--confirm-bytes` or `--max-full-bytes` ≤ 0 before any network access.
  - `full_download_cap` (`:71-97`) refuses an unknown size unless `--max-full-bytes` is given.
  - `stream_capped` (`:100-118`) reads at most cap+1 bytes.
  - `:212-218` deletes the `.partial` file on `FetchError` or any exception.
- ROR: `fetch_ror.py:79-81` rejects ≤ 0 before network access. `:91-94` refuses an unknown size. `:99` bounds the GET at `max_bytes=size`.
- Tests:
  - `test_datasets.py:574-587` (subprocess, both scripts, -1 and 0).
  - `:815-827` (cap rules), `:836-855` (stream stop), `:878-883` (unknown size, no cap), `:885-889`, `:891-896` (partial removed), `:898-908`.
  - All `ok` at `dataset-tests-final.txt:1-22, 90`.

**4. F5: VERIFIED fixed.**
- `SchemaVersionSuite.scala:187-199` matches exactly one `DecodeFailure("ResearcherMetrics", msg)` that names both v4 fields. A control check shows that adding those fields decodes to the fixture.
- `PairCanonicalizationSuite.scala:82-101` has an unswapped control, finds the `CoreErrorException` in the cause chain, and asserts `NonCanonicalPair(r1, r2)`.
- In `Wire.scala:115-135`, `structural` now prefers `CoreErrorException.find` and otherwise builds the message with `describe`, which joins the cause chain.
- Covered by `ValidationSuite.scala:444-454`, which asserts the message is not `"$"` and contains "missing keys in dictionary: " and "title".

**5. F6: VERIFIED for recorded commands and internal consistency; digests UNVERIFIED (cannot run shasum).**
- `StableIdSuite.scala:51-52, 266-270, 281-291` (and `CoauthorEdgeSuite.scala:184-185`) now record the exact `printf … | shasum -a 256` line and its `-> <digest>` output for:
  - the COAUTHORED_WITH edge,
  - both chunks,
  - the snapshot, the claim and the ER run,
  - the decision.
- Each asserted ID is the first 32 hex characters of the recorded digest.
- The reviewer recounted every length prefix by hand and all are correct. Examples: `20:scholarchain/edge/v2`, `22:coauthor-policy-2026.1`, `32:scholarchain/dataset-snapshot/v1`, `45:Josiah Carberry coauthored with Ada Lovelace.`, `43:s3://scholarchain-curated-example/mentions/`, `16:er-policy-2026.1`.
- Not edited: the edge golden `a34df29613d270b15d5d96c57269c387` is the same value cited in the earlier review. The other ID goldens have no earlier value in the tree to compare against (UNVERIFIED). The documented golden edits are URI-only (`SchemaVersions.scala:88-97`), and no ID hashes those URIs.

**6. F7: VERIFIED fixed.** `test_datasets.py:684-695` compares `script_sha256` and `dslib_sha256` with the current file digests and pins `samples_sha256sums_sha256`. It passes at `dataset-tests-final.txt:69`.

**7. F9 and supportingWorksUri: VERIFIED, with N3.**
- Scaladoc:
  - `Bibliographic.scala:548-554` describes `maximumTeamWorksUri` as "per-record pointer, not a window-wide prefix".
  - `Bibliographic.scala:330-333, 454-460` and `Graph.scala:63` describe `supportingWorksUri` as per edge and per window.
  - `SchemaVersions.scala:88-97` describes both changes.
- Goldens:
  - `golden/ResearcherMetrics.json:1` contains `…/window=2018-2020/res-9d92d17d….jsonl`.
  - `golden/GraphEdge.json:1` contains `…/window=2018-2020/edge-a34df296….jsonl`.
- The new `CoauthorEdgeSuite.scala:214-260` test would fail on a shared-prefix value. Line 218 compares with `supportingWorksUriFor(edge)`, line 219 rejects a trailing `/`, and line 220 requires `/edge-<hex>.jsonl`. It also checks that sibling and other-window URIs differ and are not prefixes of each other.

**8. MatchDecision and edge-ID deviation: VERIFIED.**
- `MatchDecision.scala:38-42` has `rulesFired`, `modelVersion` (model or prompt version, `:24`) and `decidedAt`.
- These are validated at `:141-144` (`Checks.instantUtc`) and present in `golden/MatchDecision.json`.
- The deviation is documented in the `graphEdgeId` scaladoc at `StableIds.scala:87-112` and tested by `StableIdSuite.scala:543-573`.

### B. Original checks on the final tree

**9. PASS, with N2 and the accepted F8.**
- Licenses: each `license.file` exists (`test_referenced_files_exist`, `test_datasets.py:248-252`).
- The ROR bulk md5 is labelled "published, not yet verified locally" (`:801`). Crossref Public Data File checksums are labelled "(unverified)" (`:540`).
- dblp observed sizes cite local raw files and HEAD values (`:136-148`).
- `dtd_url`: see N2.

**10. PASS.**
- The 17 spec fields are at `course-spec.md:471-489`. `REQUIRED_DATASET_FIELDS` (`test_datasets.py:63-68`) covers them, and `test_required_fields` passes.
- Portfolio: `dataset-manifest.yaml:64-76` lists required members `[dblp, openalex, crossref, opencitations]`. OpenAlex, Crossref and OpenCitations are in the course table at `course-spec.md:442-444`.
- ROR is in `extras_outside_table` and does not count toward the portfolio (`test_datasets.py:220-221`).
- dblp's purpose is still implicit (`role: primary`, `:100-102`), as accepted in the earlier review.

**11. PASS.**
- Coauthor edge: `StableIds.scala:73-168`, pinned at `StableIdSuite:51-58` and `CoauthorEdgeSuite:184-186`.
- Chunk: `:170-209`, pinned at `StableIdSuite:266-277`.
- Run: `:264-306`, pinned at `StableIdSuite:119-141, 287`.
- Pair: `ResearcherPair.scala:21-32`, tested at `PairCanonicalizationSuite:15-34`.
- Undirected ordering in `graphEdgeId` (`:121-123`) uses the same `String` order as the pair rule.

**12. PASS.** Covering tests by case:

| Case | Covering tests |
|---|---|
| Missing provenance | `ValidationSuite:28-50` (exact `MissingProvenance`) |
| Invalid confidence | `:117-138` |
| Unsupported schema version | `SchemaVersionSuite:204-234` (exact errors) |
| Malformed IDs | `ValidationSuite:142-175`, `StableIdSuite:446-467` |
| Pair ordering | `PairCanonicalizationSuite:62-112` |
| Time windows | `ValidationSuite:188-209`, `StableIdSuite:519-527` |

All of these suites pass at `sbt-check-final.txt:34,49,52,37`.

**13. PASS.**
- dblp defaults to a 32 MiB range request with a 64 MiB hard cap (`fetch_dblp.py:152-155`).
- `--full` needs a positive `--confirm-bytes` (`:136-146`).
- ROR full mode needs a URL and a size of at most 64 MiB (`fetch_ror.py:75-85`).
- OpenAlex, Crossref and OpenCitations full-mode refusals are enforced by `test_full_pull_requires_confirmation` (`test_datasets.py:553-572`, passing).
- Overwrites are refused by `dslib.py:180-188` and `fetch_dblp.py:222-224`, and by the OpenAlex tests at `:743-752`.

**14. PASS.**
- An email-pattern grep over datasets, modules, project, docs and .claude returned 0 hits. A key, secret or token assignment grep (AKIA, ghp_, sk-) returned 0 hits.
- Optional contact and API-key values come only from the environment (`dslib.py:101-110`) and are redacted (`:94-98`).
- The privacy escalation from the earlier review (real names and ORCIDs under CC0) still applies.

**15. PARTIAL: N1, N3 and N5.**
- F5 is resolved.
- `LocalRawProvenanceTests` and the dblp prefix recompute run only where raw files exist. They did run here (`dataset-tests-final.txt:24, 37`, `ok`, not skipped).

**16. PASS.**
- SUPPORTED_BY: `Enums.scala:210-223`, pinned at `GraphModelSuite:79, 123, 136`.
- Cap: `Bibliographic.scala:586-629`, `ScholarChainConfig.scala:169-172`, `reference.conf:61`.
- v4 rules: `Bibliographic.scala:631-698`.
- Tests: `ResearcherMetricsSuite` (15 tests, 0 failed, `sbt-check-final.txt:28`).

**17. PASS.**
- `SchemaVersionSuite:99-200` rejects every version before the current one, the frozen `golden/v1/Venue.json` and the frozen `golden/v3/ResearcherMetrics.json`.
- The reasoning is in `SchemaVersions.scala:72-81`.
- QueryPlan v1 and AnswerClaim v2 are still current (`SchemaVersionSuite:38-39`).

**18. PASS.**
- `VersionLedger.scala:216-222` matches the ISO pattern against the whole quoted value, anchored at both ends.
- Only `ivyStringLiteral` matches are exempt (`:230`), and each one is judged separately, so a real ivy string on the same line as a timestamp is still flagged.
- `selfTest` at `:301-331` covers "ivy with date-like version" and "timestamp then ivy". Its output, "scanner expectations hold", is at `sbt-check-final.txt:9`.

**19. PASS.**
- `CLAUDE.md:14`, `docs/agents.md:5,20,21,23,44`, `domain-engineer.md:14,29`, `entity-resolution-engineer.md:3,13,17,19,30`, `spark-engineer.md:17`, `hadoop-engineer.md:17` and `run-pipeline.md:22,25` agree with each other.
- No stale manifest path remains.

### C. Evidence and scope

**20. VERIFIED.**
- `sbt-check-final.txt`:
  - checkModuleBoundaries passed (`:7`), selfTest (`:9`) and ledger (`:11`) passed, and scalafmt ran (`:13-14`).
  - 12 suites, "Passed: Total 318, Failed 0, Errors 0" (`:56`).
- `dataset-tests-final.txt`: "Ran 76 tests … OK" (`:95-97`).
- The temp directory printed at `:98` has been cleaned up: Glob of `datasets/work/**` finds nothing, and the directory is ignored by `datasets/.gitignore:7`.

**21. Nothing out of scope.** Every changed or untracked path in the supplied status falls within the allowed set.

**22. Phase 3 gate**

| Gate item | Result | Evidence |
|---|---|---|
| Every record has provenance | PASS | `ValidationSuite:61-83` pins all 15 records that need provenance. Raw sidecars come from `dslib.write_sidecar:237-247`, and the build record is pinned (F7). |
| Wire-format contract tests pass | PASS | `sbt-check-final.txt:31` (WireContractSuite 81/0) and `:56` |
| Manifest validation passes | PASS | `dataset-tests-final.txt:38-51` (ManifestCompletenessTests) and `:95-97` |
| Sample scripts don't silently fetch large files | PASS (N1 test gap) | Item 13; `dataset-tests-final.txt:88, 90` |
| Pair ordering and time-window tests pass | PASS | `sbt-check-final.txt:52` (PairCanonicalizationSuite 11/0) and `:34` (ValidationSuite 46/0) |
| No license, identifier or source invented | PASS (F8 accepted; N2 pending a human decision) | Item 9 |

## 5. Ownership and boundary audit
- No path has two owners:
  - `datasets/**` belongs to dataset-engineer.
  - `modules/core/**` belongs to domain-engineer.
  - `build.sbt`, `.gitignore` and `project/VersionLedger.scala` belong to build-engineer.
  - The am-2 files belong to factory-engineer.
  - `docs/agent-runs/**` is unowned (validator warnings accepted).
  - `docs/course/**` belongs to documentation-engineer under `docs/**`.
- Who actually wrote each file is unverified, because the reviewer had no access to git history.
- Boundaries:
  - core imports nothing from other modules or AWS (grep returned 0 hits).
  - `checkModuleBoundaries` reports "all edges allowed" (`sbt-check-final.txt:7`).

## 6. Escalations for a human
- N2: decide whether `upstream_schema.dtd_url` falls under the existing F8 acceptance.
- Privacy, unchanged and for awareness only: the samples contain real names, ORCIDs and affiliation strings under CC0. The ORCID redistribution question is still pending.
- The phase evidence is missing `commit.txt` and `prompt.md` content (N6).

REQUEST_CHANGES
