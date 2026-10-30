# Phase 3 code review (code-reviewer, read-only)

Date: 2026-10-29. Working-tree review of /Users/mananpatel/CS441/scholarchain. The reviewer used only Read, Grep and Glob and ran no commands.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Read-only review of the Phase 3 working-tree changes in /Users/mananpatel/CS441/scholarchain: datasets/**, modules/core/**, the modified constitutional and build files, and VersionLedger. Checks 1 to 12 as specified.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (no shell; Read, Grep and Glob only; the GitHub MCP server did not connect)
TEST RESULTS: tests not verified by reviewer. No test output was supplied. The only test evidence in the tree, docs/agent-runs/phase-03/agent-report.md:17-18 ("Total 280"), comes from before the current tree. Its per-suite list has no ResearcherMetricsSuite, and its RISKS line 23 still says "maximumTeamWorkIds has no cap", so it predates the v4 cap and SUPPORTED_BY changes.
VALIDATION RESULTS: Checked by reading. SHA256SUMS matches the 7 manifest sample sha256 values. Spot checks match the manifest: 7 OpenAlex works with no authorships, 15 of 15 ROR records active with schema 2.1, 0 Crossref ORCIDs, 10 of 10 raw Crossref responses with message-version 1.0.0, the dblp prefix sidecar content_range total 1107081001 and md5 cbd329…, and the OpenAlex manifest sidecar counts equal the manifest's published figures.
ASSUMPTIONS: Raw files under datasets/raw/ are git-ignored. They are evidence on this machine only, not in a fresh clone. Who authored each path could not be checked (no git access), so ownership is judged by path.
RISKS: The final tree has no current sbt check or test_datasets.py result. Several manifest figures are publisher-stated web values with no stored copy.
MANUAL ACTION REQUIRED: The orchestrator or human should run `sbt check` and `python3 -I datasets/tests/test_datasets.py` on the final tree and keep the output.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: Route the findings below to dataset-engineer and domain-engineer, then run the full sbt check and dataset tests on the final tree.
```

## Verdict

REQUEST CHANGES (minor fixes only, no blockers). Tests not verified by reviewer.

## Findings

| # | Severity | Path:line | Issue | Owner |
|---|---|---|---|---|
| F1 | major (gate evidence) | docs/agent-runs/phase-03/agent-report.md:17-18, 23 | The only recorded `sbt check` pass (280 tests) predates ResearcherMetricsSuite, the v4 cap, the SUPPORTED_BY change and `checkVersionLedgerSelfTest`. The final tree has no passing run on record. | orchestrator (rerun); the path itself is unowned |
| F2 | minor | datasets/dataset-manifest.yaml:2-3 | Stale text: "docs/agents.md still names datasets/manifest.yaml, and that divergence is pending a factory-engineer amendment." am-2 is now ratified and docs/agents.md:5,21,44 names `datasets/dataset-manifest.yaml`. This is the only stale manifest-path reference in the repo. | dataset-engineer |
| F3 | minor (bug, code not yet run) | datasets/scripts/fetch_ror.py:64-65 | `name = args.dump_url.rstrip("/").split("/")[-1]`. For the documented Zenodo URL `…/v2.15-2026-10-20-ror-data.zip/content` (manifest line 747), this gives `content`. The dump would be saved as `datasets/raw/ror/dumps/content`, and every later release collides on that name. `write_raw_once` refuses the overwrite, so no data is lost, but the file name is wrong. | dataset-engineer |
| F4 | minor | datasets/scripts/fetch_dblp.py:117-130 | `--full` streams with no byte cap. If the server sends no Content-Length, `size` is -1, and `--confirm-bytes -1` then passes the guard and starts an unbounded download. The size is checked only through the MD5 after the download. Not a default path. Suggested fix: reject `confirm_bytes <= 0` and stop at `confirm_bytes` bytes. | dataset-engineer |
| F5 | minor | modules/core/src/test/scala/scholarchain/core/SchemaVersionSuite.scala:184-186; PairCanonicalizationSuite.scala:82-85 | Weak assertions. The v3 payload relabelled as v4 only checks `isLeft`, and the plain-upickle check uses `intercept[Exception]`. Both would still pass if the code failed for an unrelated reason. Assert the specific error instead. | domain-engineer |
| F6 | minor | modules/core/src/test/scala/scholarchain/core/StableIdSuite.scala:49, 259-260, 271-275 | The comments claim an outside-the-JVM cross-check, but no `-> <digest>` output is recorded for the COAUTHORED_WITH edge `a34df…`, the chunk IDs, the snapshot ID, the claim ID or the decision ID. Unlike the other golden IDs, nobody can confirm these values were not copied from the encoder. Length prefixes checked by hand (edge, chunk, run, config) are correct. | domain-engineer |
| F7 | minor | datasets/tests/test_datasets.py:660-666 | `test_build_record_has_script_and_git_fields` checks only that `script_sha256` is hex-shaped. It does not check that it equals the current build_samples.py. The build record (`git_commit` c88691d, `git_dirty: true`) therefore does not pin the code that produced the samples. | dataset-engineer |
| F8 | minor | datasets/dataset-manifest.yaml:147-150, 524-530, 645-654, 779-785, 866-875 | Publisher-stated figures have a URL and fetch date but no stored copy in the repo: dblp "1.03 GB"; Crossref 208 GB and 180 million; OpenCitations 2,559,460,009, 36 GB/250 GB and 94 files; Zenodo 39,263,398 bytes and 146,716 organisations; ORCID 237,733,993,308 bytes. They are labelled `published`, and the header (lines 17-20) says they are not verified, so nothing is invented. Under a strict reading of check 1, though, they rest only on the citation. | dataset-engineer |
| F9 | minor (docs) | modules/core/src/main/scala/scholarchain/core/model/Bibliographic.scala:543-544; modules/core/src/test/scala/scholarchain/core/Fixtures.scala:27-28 | `maximumTeamWorksUri` is documented as "the full list", but the fixture points to a window-wide prefix shared by every researcher. Spark and storage need to know whether the URI is per researcher or a prefix to filter by `researcherId`. | domain-engineer |
| F10 | info | modules/core/src/main/scala/scholarchain/core/ids/ExternalIds.scala:81-93 vs datasets/dataset-manifest.yaml:458, 834 | Core's ROR normalisation checks only the shape. The manifest, and dslib.ror_checksum_ok, describe a MOD 97-10 check. These are consistent with each other, but core accepts ROR IDs with a bad checksum, while it rejects ORCIDs with a bad checksum. | domain-engineer |

## Verification by check

### Check 1 (claims backed by evidence): PASS with F8

- Each license value maps to a datasets/licenses/*.md file that quotes the terms and gives the fetch date.
- Every acquisition sha256 is in a local .prov.json sidecar or an `inventory_sha256` entry.
- The ROR bulk md5 is explicitly "published, not yet verified locally" (line 799). Crossref Public Data File checksums are marked "unverified" (line 538).
- The arXiv claim "no arXiv ids in dblp/OpenAlex/Crossref samples" is VERIFIED by Grep. The only hit is in the OpenCitations sample, which the claim does not cover.
- Raw evidence exists only on this machine (`committed: false`).

### Check 2 (17 required fields and portfolio): PASS

- All 5 datasets have source, homepage and documentation URLs, license, snapshot and retrieval dates, retrieval command, format and compression, observed, published and estimated sizes, S3 raw prefix, sha256 acquisitions, upstream_schema.version, subset_rule, update_method, linkage_keys, privacy_notes, limitations, validation_commands and owner.
- `test_required_fields` and `test_new_required_fields_are_well_formed` enforce this.
- dblp's "purpose" is implicit (role: primary, no `justification`), which is accepted as deferred.
- Portfolio: dblp plus OpenAlex, Crossref and OpenCitations, which is 3 table datasets. ROR is excluded from the count (manifest lines 64-76, `test_portfolio_consistent`).

### Check 3 (stable ID formulas): PASS

- Coauthor edge: `H(edge/v2, COAUTHORED_WITH, low, high, start, end, policyVersion)` (StableIds.scala:87-141). The pair is canonical, so both argument orders give the same ID. Inverted windows and non-token policy versions are rejected.
- Chunk: `H(chunk/v1, entityId, sourceVersion, docType, ordinal|"", sha256(text))` (StableIds.scala:151-182).
- Run: `H(run/v2, stage, commit, datasetId, mv|"", mc|"", configHash, n, sorted URIs)`. No timestamp is an input. The commit must be 40 hex characters and the config hash must be a sha256 reference (StableIds.scala:252-279). The config hash covers the sorted key/value parameters (StableIds.scala:300-304).
- Pair rule: `String.compareTo` on the ASCII `res:` form, with self-pairs rejected (ResearcherPair.scala:21-32).

### Check 4 (validation and the test covering each case): PASS (code read; not executed)

| Case | Covering test |
|---|---|
| Missing provenance | ValidationSuite "decode rejects a data record without provenance (absent)", "...null provenance", "...nested evidence item with null provenance"; MatchDecisionSuite "a decision without provenance..." |
| Confidence out of range | ValidationSuite "confidence outside [0, 1] or NaN is rejected"; MatchDecisionSuite "decode rejects an out-of-range confidence" |
| Unsupported schema version | SchemaVersionSuite "unsupported schema versions are rejected before structural decoding", "an unsupported version of a nested record is rejected" |
| Malformed IDs | ValidationSuite "decode rejects a malformed researcher ID" and "...wrong kind"; StableIdSuite "parse rejects malformed IDs" |
| Pair ordering | PairCanonicalizationSuite "decode rejects a coauthor edge whose pair is not in canonical order" and "an undirected graph edge must store endpoints in canonical order" |
| Time windows | ValidationSuite "TimeWindow.of rejects startYear > endYear...", "decode rejects an inverted time window on a coauthor edge", "...in metrics and query plans" |

### Check 5 (fetchers: large downloads, overwrites): PASS with F3 and F4

- No fetcher downloads a full corpus by default:
  - dblp: 32 MiB Range request, 64 MiB hard cap; a 200 response over the cap raises.
  - OpenAlex: works mode by default; `snapshot` needs `--full --confirm-bytes`.
  - Crossref and OpenCitations: `--full` exits with code 3.
  - ROR: `--full` needs `--confirm-bytes` of at most 64 MiB.
- Overwrites are refused in `dslib.write_raw_once` (lines 180-188), `fetch_openalex.fetch_snapshot_file` (lines 188-209) and fetch_dblp full mode (lines 134-136).

### Check 6 (personal data, secrets): PASS

- Grep for email patterns and key, secret or token assignments outside datasets/raw: 0 hits. Grep of the raw sidecars for mailto, api_key or `@`: 0 hits.
- The fixtures use ORCID's fictitious test person (0000-0002-1825-0097) and DOI prefix 10.5555.
- reference.conf holds placeholders only.
- Escalation: the samples contain real researcher names, ORCIDs and OpenAlex raw affiliation strings, which can include postal addresses. This is CC0 data and documented in privacy_notes. Raised for human awareness only.

### Check 7 (tests that pass when broken): F5, F6, F7

- Golden JSON alone cannot rule out a golden edited to match wrong output.
- The mitigations are the external-shasum ID pins in StableIdSuite and CoauthorEdgeSuite:186, and the independent `spec` in ResearcherMetricsSuite:29-30. The golden values checked are internally consistent: ResearcherMetrics v4 counts, and the GraphEdge property order and values.
- The dblp prefix recomputation and raw-sidecar checks skip when the raw files are absent (test_datasets.py:434-435, 816-817). On a fresh clone, raw-derived manifest numbers are checked only for internal consistency.

### Check 8 (SUPPORTED_BY, cap, v4): PASS

- SUPPORTED_BY has 11 endpoint pairs: 5 static kinds to {WORK, TEXT_CHUNK}, plus WORK to TEXT_CHUNK (Enums.scala:210-223). They are pinned by GraphModelSuite "SUPPORTED_BY allows exactly...". `clm:`, `evd:` and `bnd:` are rejected in both positions.
- Cap: default and maximum are 100. ConfigLoader enforces [1, 100] (ScholarChainConfig.scala:169-172). Selection is earliest year, then lowest work ID, then stored sorted by ID. `validateWithCap` requires exactly min(cap, count).
- v4: count and URI are both present exactly when count > 0. A list must be empty when `maximumCoauthorsOnOnePaper` is 0.

### Check 9 (v1 and v3 retirement): PASS

- Retirement is justified because no stage ever wrote v1 or v3 data, and Provenance v2 is embedded in every record.
- Frozen real old payloads (golden/v1/Venue.json with Provenance v1; golden/v3/ResearcherMetrics.json without the count or URI) are kept and must be rejected.
- QueryPlan v1 and AnswerClaim v2 stay readable through their goldens.
- No rejection test was found that should have kept a compatibility read.

### Check 10 (VersionLedger ISO-8601 exemption): PASS (code read; selfTest not executed)

- The exemption applies only to `ivyStringLiteral` matches. `isIsoDateTime` strips the surrounding quotes and requires a full `^…$` match over the whole quoted string (VersionLedger.scala:216-231).
- The coordinate, bare-version and dynamic patterns are not exempt.
- `findAllIn(...).exists(!iso)` still flags a real ivy string on the same line as a timestamp.
- A real `org:name:version` cannot be entirely ISO-shaped; the org would have to look like `2026-10-27T10` or be two digits.
- selfTest covers "ivy with date-like version" and "timestamp then ivy". build.sbt:203-211 and 256 wire it into `check` before `checkVersionLedger`.

### Check 11 (ownership consistency): FAIL on F2 only

- CLAUDE.md:14, docs/agents.md:5, 22 and 24, domain-engineer.md:14 and 23, entity-resolution-engineer.md:17, 18 and 30, spark-engineer.md:17, and run-pipeline.md:25 all agree. MatchDecision, MatchOutcome, the decision ID and the codec belong to domain-engineer in core. Policy, features, thresholds and the adjudication schema belong to entity-resolution-engineer.
- Repo-wide Grep for `manifest.yaml`: only dataset-manifest.yaml:2-3 is stale. validate-agents.sh:192 is correct.

### Check 12 (Phase 3 gate)

| Gate item | Result | Basis |
|---|---|---|
| Every record has provenance | PASS (read) | ValidationSuite:61-83 pins the 15 provenance-carrying records. Runtime records are exempt by design. Raw files have sidecars; samples have manifest `derived_from` plus the build record (with F7). |
| Wire-format contract tests pass | CANNOT VERIFY | No current output; F1 |
| Dataset manifest validation passes | CANNOT VERIFY | test_datasets.py not run by the reviewer; the recorded "47 ok" cannot be tied to the final tree |
| Sample scripts do not silently fetch large files | PASS (read) | Check 5; minor F3 and F4 |
| Pair ordering and time-window tests pass | CANNOT VERIFY | The tests exist (check 4) but were not run |
| No license, identifier or source invented | PASS (read), F8 noted | Check 1 |

## Ownership and boundary audit

- datasets/** belongs to dataset-engineer and modules/core/** to domain-engineer.
- CLAUDE.md, docs/agents.md and .claude/** belong to factory-engineer.
- build.sbt, .gitignore and project/VersionLedger.scala belong to build-engineer.
- docs/agent-runs/phase-03/ is unowned; the related validator warnings are already accepted.
- No path has two owners. Who actually wrote each path is unverified.
- Boundaries: core imports only scholarchain.core, upickle/ujson, Typesafe Config, java.* and scala.*. Grep found no imports of other modules or AWS. No services dependency.

## Escalations for a human

- Privacy (no change requested): the committed samples hold real researcher names, ORCIDs and affiliation strings under CC0. The ORCID Public API redistribution question is still pending a human decision (excluded-sources.md:59-66).
- Before this phase is accepted, someone must run and keep a fresh `sbt check` and dataset test run on the final tree (F1).

REQUEST_CHANGES
