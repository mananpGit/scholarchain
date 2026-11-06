# Phase 4c dataset-engineer run record

Owner: dataset-engineer. Run date: 2026-11-06. No commits, pushes, or AWS calls were made.
Network use: one GET to dblp.org (the DTD) and read-only fetches of OpenAlex documentation and terms pages.

## New files

| Path | sha256 | Committed? |
| --- | --- | --- |
| datasets/raw/dblp/dtd/dblp-2023-06-28.dtd (13,134 bytes) | 03ec35cb34a4227572a0e89da407b06b6e44a6cc23e19cabc3b49b702a5f897d | No (datasets/raw/ is git-ignored; write-once raw) |
| datasets/raw/dblp/dtd/dblp-2023-06-28.dtd.prov.json | 9f6dfcd593231a0270827276c324c399092c6356a772584b11be3d36efc69295 | No (git-ignored) |
| datasets/build-records/phase-04c/abstract-license.md | bf7d14e2f78107ab8033af85a7b172cd90a65507308e04bbff88540a12820286 | Untracked, for the human |
| datasets/build-records/phase-04c/agent-report.md (this file) | not recorded here (a file cannot contain its own hash); run `shasum -a 256` on it | Untracked, for the human |

## Modified files (sha256 after the change)

| Path | sha256 | Change |
| --- | --- | --- |
| datasets/scripts/fetch_dblp.py | 6e737d6962291c04e210dd154566d242758f927ab69dcda3ce16b13af7be2d92 | New `--dtd NAME` stage: one GET to https://dblp.org/xml/release/NAME, 1 MiB cap, HTML and non-DTD bodies refused, write-once to datasets/raw/dblp/dtd/ with a sidecar. Cannot be combined with --full. This hash equals the `script_sha256` in the DTD sidecar. |
| datasets/tests/test_datasets.py | 257d7bf79dc14b1d77bd39d3a7957db3ebae9ca61c6d55b7ce0d7741c884a17d | Added DblpDtdTests (4 tests) and FetchDblpDtdStageTests (4 tests). No existing test changed. |
| datasets/dataset-manifest.yaml | bedefb3134fa88cf17d1dd001c3706f488349500e4fb7d8f47205c9a00d9fc13 | manifest_version 2026-11-06.1 -> 2026-11-06.2; retrieval_window_utc end -> 2026-11-06T15:59:24Z; new `pipeline_phase_04c`; dblp `upstream_schema` DTD integrity record (dtd_url, verified dtd_url_status, dtd_doi, dtd_path, dtd_sha256, dtd_bytes, dtd_retrieved_on/at); new dblp acquisitions entry for the DTD; one dblp limitation reworded (the DTD was fetched from dblp.org without a challenge). |
| datasets/schemas/dblp.md | 64ad0cda38c5fc0c4dc3ea2d1ead09f20e069e3013365abcc6b4129aee4048ea | The "unverified" DTD note replaced with the fetched URL, path, size, and sha256. |

## Commands and exit codes

| Command | Exit |
| --- | --- |
| `python3 -I datasets/tests/test_datasets.py` (baseline, before changes) | 1 (144 run, 143 pass, 1 fail) |
| `python3 -I datasets/scripts/fetch_dblp.py --dtd dblp-2023-06-28.dtd --dry-run` | 0 |
| `python3 -I datasets/scripts/fetch_dblp.py --dtd dblp-2023-06-28.dtd` | 0 ("dblp-2023-06-28.dtd: written") |
| `shasum -a 256` / `wc -c` / `file` / `head` / `grep -c` on the DTD and sidecar | 0 |
| `python3 -I datasets/tests/test_datasets.py` (after changes) | 1 (152 run, 151 pass, 1 fail, 0 skipped) |
| `mkdir -p datasets/build-records/phase-04c` | 0 |
| `shasum -a 256 ...` on new and modified files; `git status --short`; `git diff --stat` | 0 |
| Read-only inspection (`ls`, `grep`, `sed -n`, `cat`, `head`) of datasets/ files, and a grep of modules/ for manifest_version pins | 0 |
| WebFetch of the OpenAlex pages listed in abstract-license.md (S1 to S8) | completed. The docs.openalex.org URLs returned 301 to help.openalex.org, which was then fetched. |

## Test results

- Final run: `python3 -I datasets/tests/test_datasets.py`, exit 1. Ran 152, passed 151, failed 1, skipped 0.
- The 8 new tests pass: DblpDtdTests.{test_manifest_records_a_verified_dtd, test_snapshot_doctype_names_this_dtd,
  test_stored_file_matches_recorded_checksum_and_size, test_reader_entity_table_covers_the_dtd} and
  FetchDblpDtdStageTests.{test_one_get_to_dblp_org_and_write_once, test_refuses_bad_names_and_mixed_modes_before_network,
  test_html_error_and_non_dtd_bodies_write_nothing, test_dry_run_touches_no_network}.
- The one failure was already there before this run, in the baseline:
  `DriverChecksumLookupTests.test_every_local_bounded_run_input_has_a_checksum`, line 771,
  `AssertionError: 9 != 7`. The test reads (read-only) the hadoop file
  `modules/hadoop/src/test/scala/scholarchain/hadoop/pipeline/LocalBoundedRun.scala` and pins its number of
  distinct sample inputs at 7. Commit 881090b ("phase04c - hadoop code edits for mixed snapshot and spread")
  added the spread slice and the OpenAlex subset, so there are now 9. This is a drift tripwire. It was not
  edited here, because the task forbids weakening tests and it is outside the DTD and license tasks. Whether the
  pin should become 9 (both new inputs are listed in the manifest with sha256) needs a human decision and a
  separate dataset-engineer work order.
- The two DTD file checks skip when the git-ignored raw DTD is absent (for example in CI), following the existing
  raw-prefix test pattern. They ran and passed locally.

## Refused commands

| Command | Refused by | Action |
| --- | --- | --- |
| `git check-ignore -v datasets/raw/dblp/x datasets/build-records/x datasets/work/x` | agent-fence (not in the dataset-engineer Bash allowlist) | Skipped. Read `.gitignore` with grep instead; `git status --short` later confirmed that the raw DTD is not tracked. |
| `grep -o '<!ENTITY ...' ... \| awk '{print $2}'` | agent-fence (awk not allowlisted) | Skipped. Re-ran without awk. |

No fence rules were read and no other route was looked for.
