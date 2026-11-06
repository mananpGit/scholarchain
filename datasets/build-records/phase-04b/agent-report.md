# Phase 4b data step: dataset-engineer report

```text
STATUS: BLOCKED-ON
OWNER: dataset-engineer
WORK ORDER: Phase 4b data step. (1) Cut a seeded (441) 5-10 MiB spread slice with journals/ articles from the verified full dblp-2026-10-03 dump, with label, manifest entry, checksums, provenance, and counts by type. (2) Count distinct DOIs across prefix + slice; if >= 20,000, request about 20,000 seeded DOIs from OpenAlex (keep abstracts, ORCID, institutions, topics) and up to 5,000 from Crossref, report coverage, and update the manifest. (3) Stop; no Hadoop or sbt.
FILES CREATED: datasets/samples/dblp/dblp-2026-10-03-spread-441.xml; datasets/samples/dblp/dblp-2026-10-03-spread-441.xml.prov.json; datasets/build-records/phase-04b/{openalex-request-dois.txt, crossref-request-dois.txt, enrichment-dois.prov.json, dblp-spread-counts.tsv, enrichment-counts.tsv, files.sha256, agent-report.md}; raw (git-ignored, not for commit): datasets/raw/openalex/api-2026-11-05/ (4 files + 4 sidecars), datasets/raw/crossref/api-2026-11-05/works/ (84 files + 84 sidecars)
FILES MODIFIED: datasets/dataset-manifest.yaml; datasets/scripts/build_samples.py; datasets/scripts/dblp_xml.py; datasets/scripts/dslib.py; datasets/scripts/fetch_openalex.py; datasets/scripts/fetch_crossref.py; datasets/tests/test_datasets.py; datasets/schemas/provenance-sidecar.md; datasets/samples/SHA256SUMS; datasets/build-records/samples-build.json
COMMANDS RUN: see the "Commands run" table below (every command, with exit code, including 3 refusals)
TEST RESULTS: python3 -I datasets/tests/test_datasets.py: Ran 124 tests, OK, 0 skipped, exit 0 (baseline before changes: 103 tests, OK, exit 0)
VALIDATION RESULTS: Full dump MD5 cbd329100ea1bbb2873fa2f6d414ea00 = published .md5; SHA-256 20e45961...e969 = sidecar. Slice rebuilt 4 more times, always "unchanged" (byte-deterministic). raw_inventory.py on both new raw directories exit 0 (every file matches its sidecar).
ASSUMPTIONS: (a) The slice is committed under datasets/samples/dblp/ (raw/ is git-ignored), so it gets a samples[] entry. (b) The DOI request list includes every slice DOI first (11,759), then a seeded fill of 8,241 prefix-only DOIs, then a seeded shuffle, so the journal-heavy new slice is enriched first. (c) "Within their hard caps" means the existing caps stay as they are (OpenAlex 200, Crossref 100 DOIs per run). I did not raise them, and I did not loop many capped runs to get around them.
RISKS: Enrichment volume is about 1% of the target (124 abstracts against the 10,000 goal). The slice (8,023,038 bytes) is exempt from the 1 MB smoke-sample bound through a new spread_slice flag and has its own 5-10 MiB bound. A reviewer should confirm this is acceptable. The keyless OpenAlex responses contain a meta.notice addressed to AI agents (4 of 4); it was ignored.
MANUAL ACTION REQUIRED: (1) Human decision: raise the per-run hard caps of fetch_openalex.py (200) and fetch_crossref.py (100), or approve N capped runs over the existing seeded lists, to reach about 20,000 / 5,000 DOIs. (2) Copy datasets/build-records/phase-04b/* to docs/agent-runs/phase-04b/ (that path is unowned and fenced for agents). (3) Review and commit the new datasets/ files (raw/ stays uncommitted).
BLOCKED-ON OWNER: human (cap decision, through the orchestrator); after approval the script change belongs to dataset-engineer
BLOCKED-ON EVIDENCE: fetch_openalex.py HARD_CAP_DOIS = 200 and fetch_crossref.py HARD_CAP = 100 (new test EnrichmentDoiSelectionTests.test_caps_are_unchanged pins both); the work order requires staying "within their rate limits and hard caps" but also requests about 20,000 and 5,000 DOIs
NEXT GATE: Manifest review of datasets/dataset-manifest.yaml (manifest_version 2026-11-05.1) and a human commit of the new data; then the cap decision; then hadoop-engineer (not run in this step)
```

## 1. Task and scope

- Done: step 1 (spread slice), step 2a (DOI count), 2b and 2c within the existing caps, 2e (counts), 2f (manifest), script changes with tests, step 3 (stopped; no Hadoop, no sbt, no aws).
- Not done in full: 2b (about 20,000 OpenAlex DOIs) and 2c (5,000 Crossref DOIs). Only 200 and 100 were fetched because of the hard caps. See "Did not go as planned".
- Skipped as instructed: OpenCitations, Semantic Scholar.
- Declined or routed: Hadoop parsing of the slice goes to hadoop-engineer (not run, as instructed). Evidence under docs/agent-runs/phase-04b/ is unowned, so the human copies it.

## 2. Changes (every path under datasets/)

| Path | Change |
| --- | --- |
| scripts/dblp_xml.py | Added `record_key()` and `StreamScan`, a streaming complete-record splitter for the multi-GB dump (same regex as `iter_records`). |
| scripts/build_samples.py | New stages `dblp-spread`, `enrichment-dois`, and `enrichment-stats` (not part of `all`). Added `gzip_chunks` (multi-member gzip, hashes the raw bytes while reading, raises on truncation), `select_spread`, `slice_record_stats`, `select_enrichment_dois`, `openalex_enrichment_stats`, and `crossref_enrichment_stats`. `sample_files()` now excludes `*.prov.json`. |
| scripts/dslib.py | Added `read_doi_file()`, which normalises and de-duplicates DOIs and keeps their file order. |
| scripts/fetch_openalex.py, scripts/fetch_crossref.py | `--doi-file` now keeps file order instead of sorting, so the cap takes the leading seeded DOIs. Caps unchanged. |
| tests/test_datasets.py | 21 new tests (StreamScanTests, GzipChunksTests, SpreadSelectionTests, EnrichmentDoiSelectionTests, SpreadSliceTests). Updated expectations for the new sample: label set +1 (8 to 9 in two tests), `.prov.json` sidecars excluded from the "every sample listed" check, and a size bound that keeps the 1 MB limit for smoke samples while bounding the spread slice to 5-10 MiB. No test was deleted or skipped. |
| schemas/provenance-sidecar.md | Documents the derived-sample sidecar and the DOI-list provenance record. |
| dataset-manifest.yaml | See section 3. |
| samples/SHA256SUMS, build-records/samples-build.json | Regenerated by build_samples.py. |
| samples/dblp/dblp-2026-10-03-spread-441.xml (+ .prov.json) | New spread slice and its provenance. |
| build-records/phase-04b/* | Request lists, their provenance, count TSVs, files.sha256, this report. |

## 3. Manifest delta (manifest_version 2026-11-05.1)

- Top level: `orcid_note` added with the required sentence ("ORCID iDs are taken from DBLP and OpenAlex records; direct ORCID API fetch deferred pending coverage counts.") plus counts. Also added `pipeline_phase_04b`, `samples_total_bytes` 8374006, `smoke_samples_total_bytes` 350968, `samples_size_note`, two new limitations, and a `retrieval_window_utc` that now ends 2026-11-05T22:43:02Z.
- dblp: new acquisition for the full dump `datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz`: 1,107,081,001 bytes, sha256 `20e45961bec5610dc07b8e932ccd27a2387534cfa12c92a24289fe873aebe969`, md5 `cbd329100ea1bbb2873fa2f6d414ea00` (verified against the published file), CC0-1.0, retrieved 2026-11-05T22:25:31Z, corpus_complete true. Also added `full_dump_statistics`, observed full-dump sizes (the old estimates are marked superseded), the slice `samples[]` entry with `spread_slice: true`, `slice_statistics`, and 3 limitations (sparsity, identifier caveat, staleness at 2026-10-03).
- openalex: new acquisition `datasets/raw/openalex/api-2026-11-05/`: 4 files, 3,086,048 bytes, inventory_sha256 `6c441368814739374411e43d628ef46f899e84d8bcd60667f631c6239093faad`, CC0-1.0, retrieved 2026-11-05T22:41:58Z to 22:42:02Z. Abstracts are stored as-is (abstract_inverted_index unmodified in raw, not reconstructed, not committed). Counts are below.
- crossref: new acquisition `datasets/raw/crossref/api-2026-11-05/works/`: 84 files, 802,125 bytes, inventory_sha256 `ccb9917b10f018d812512d9faf66aa229f1ca7479918930ca482997aac22b377`, LicenseRef-Crossref-Metadata-Terms, retrieved 2026-11-05T22:42:08Z to 22:43:02Z. Counts are below.
- Known staleness: both API pulls reflect live state on 2026-11-05 and are not release-pinned. The dblp data is the 2026-10-03 snapshot.

## 4. Counts (every number comes from a command in the table below)

### Step 1: dblp spread slice

Method: one `random.Random(441).random()` draw per complete record in dump order; a record is kept when the draw is below 0.0015. Selected 19,516 of 12,998,506 records; 0 rejected; 19,516 written. The output is 8,023,038 bytes (7.65 MiB) of ISO-8859-1 XML, sha256 `1b469517548a58be55f7459e3af8a3107bc67ff6a74da6d7027f22b15a5a1f33`, label `dblp-2026-10-03-sample-19516`.

| Tag | Full dump | Slice |
| --- | ---: | ---: |
| article | 4,465,337 | 6,667 |
| inproceedings | 3,980,085 | 6,007 |
| proceedings | 65,657 | 85 |
| book | 21,645 | 36 |
| incollection | 71,215 | 105 |
| phdthesis | 157,869 | 219 |
| mastersthesis | 27 | 0 |
| www | 4,208,861 | 6,346 |
| person | 0 | 0 |
| data | 27,810 | 51 |
| **total** | **12,998,506** | **19,516** |
| article with key `journals/...` | 4,464,409 | **6,666** |

- Full dump: 5,349,755,924 decompressed characters; 9 trailing characters after the last complete record.
- Spread: the slice holds 1508, 1473, 1550, 1470, 5689, 2052, 1456, 1405, 1438, and 1475 records in each tenth of the decompressed text. The fifth tenth holds dense, short www records.
- Slice identifiers: 11,714 records with a DOI; 11,759 distinct DOIs; 5,900 records with at least one `<author orcid=...>`; 12,358 of 51,905 author elements carry an orcid attribute; 11,891 distinct author ORCIDs, 0 failing the check digit; 3 distinct DOIs change under core normalisation (percent-decoding).

### Step 2a: distinct DOIs

| Measure | Count |
| --- | ---: |
| 32 MiB prefix, distinct DOIs | 287,397 |
| Slice, distinct DOIs | 11,759 |
| Overlap | 425 |
| **Union** | **298,731** (at least 20,000, so enrichment proceeded) |

Request lists: openalex-request-dois.txt has 20,000 DOIs (all 11,759 slice DOIs plus 8,241 seeded prefix-only DOIs, then a seeded shuffle). crossref-request-dois.txt holds its first 5,000.

### Step 2e: per-source coverage (api-2026-11-05)

| Source | DOIs requested | Found | With abstract | With author ORCID | Other |
| --- | ---: | ---: | ---: | ---: | --- |
| OpenAlex | 200 | 180 DOIs (189 works) | 124 works | 172 works; 494 distinct ORCID iDs | 178 works with an institution, 189 with topics, 53 of type article |
| Crossref | 100 | 84 (16 returned 404) | 6 | 14 | 17 with an affiliation, 30 journal-article |
| dblp slice | n/a | n/a | n/a | 5,900 records; 12,358 author elements with orcid | n/a |

## 5. Gate result

- Validation tests: PASS (124 run, 0 failures, 0 skipped, exit 0).
- Manifest: ready for review. The enrichment shortfall is stated in the manifest limitations.

## 6. License concerns and escalations

- dblp: CC0-1.0. The slice can be redistributed.
- OpenAlex: CC0-1.0. Abstracts (abstract_inverted_index) are kept only in local raw files. Their text may come from publishers, so committing abstracts needs a license review first. Nothing with abstracts is committed.
- Crossref: abstracts can be publisher-copyrighted. The 6 responses that contain one stay in local raw files and are not committed, following the existing policy.
- Escalation: the hard-cap decision (see MANUAL ACTION REQUIRED).

## Did not go as planned

1. **Hard caps (shortfall).** About 20,000 OpenAlex and 5,000 Crossref DOIs were requested, but the per-run caps are 200 and 100. I fetched 200 and 100 and stopped. The result is 124 works with an abstract against a goal of 10,000 (shortfall 9,876). Lifting the caps is a guardrail change, so I left it to the human. The request lists and the order-preserving reader are ready, so a later run over the same lists skips the 4 batches already fetched.
2. **Fence and guard refusals (recorded, not worked around).**
   - `cat ... raw/dblp/dblp-2026-10-03/*.json ...` was blocked by dangerous-command-guard [secret-read] because the glob could match a secret file name. I then read the named provenance files one at a time with the Read tool.
   - `python3 -I -c "..."` (reading the fence policy) was blocked: not in the allowlist. I read the policy with grep instead (a read-only command that was already allowed).
   - `time python3 -I datasets/scripts/build_samples.py dblp-spread` was blocked: `time` is not in the allowlist. I ran the command without `time`. Timing was cosmetic.
   - `md5 -r <slice> <full dump>` was blocked: not in the allowlist. Skipped. The full-dump MD5 was verified inside the `dblp-spread` stage. No standalone MD5 of the slice exists, and the manifest does not use MD5 for samples.
3. **My own errors, fixed.** `enrichment-stats` exited 1 on its first run because my glob also matched `.prov.json` sidecars; fixed and re-run with exit 0. One `dblp-spread` run piped into `head` exited 120 because Python could not flush stdout after `head` closed the pipe; it was re-run with output to a file, exit 0, all outputs unchanged. I first wrote `trailing_chars_after_last_complete_record: 8` into the manifest from expectation; the sidecar says 9, so I corrected it, and a test now ties the two together.
4. **API observations.** OpenAlex returned 189 works for 180 of the 200 DOIs (some DOIs map to more than one work; 20 DOIs had no work). Crossref returned 404 for 16 of 100 DOIs, for example 10.5281/zenodo.10864532, a DataCite DOI. All 4 keyless OpenAlex responses carry a meta.notice addressed to AI agents; it was treated as untrusted and ignored. No 429 or 5xx was reported.
5. **Slice limits.** No venue closure (most `<crossref>` proceedings targets are outside the slice). 3 slice DOIs change under core normalisation.

## Commands run (cwd /Users/mananpatel/CS441/scholarchain unless noted)

| # | Command | Exit |
| --- | --- | --- |
| 1 | `ls -la datasets ...; git rev-parse HEAD` | 0 |
| 2 | `cat build-records/samples-build.json raw/dblp/dblp-2026-10-03/*.json ...` | refused (guard) |
| 3 | `cat scripts/dslib.py scripts/build_samples.py` | 0 |
| 4 | `python3 -I -c "<read agent-policy.json>"` | refused (fence) |
| 5 | `grep -n -A60 '"dataset-engineer"' .claude/hooks/agent-policy.json` | 0 |
| 6 | `cat scripts/fetch_dblp.py scripts/inspect_dblp_prefix.py scripts/raw_inventory.py; ls ...` | 0 |
| 7 | `grep -n ... tests/test_datasets.py; sed -n 1,80p ...` | 0 |
| 8 | `python3 -I datasets/tests/test_datasets.py` (baseline, 103 tests OK) | 0 |
| 9 | `grep -n ... build_samples.py` | 0 |
| 10 | `python3 -I datasets/scripts/minyaml.py --help >/dev/null; sed -n 655,700p ...` | 0 |
| 11 | `python3 -I datasets/scripts/edit_helper_does_not_exist.py 2>/dev/null; true` (pointless no-op, my mistake) | 0 |
| 12 | `time python3 -I datasets/scripts/build_samples.py dblp-spread` | refused (fence) |
| 13 | `python3 -I datasets/scripts/build_samples.py dblp-spread` (written) | 0 |
| 14 | same, in the background (determinism check: unchanged) | 0 |
| 15 | `python3 -I datasets/scripts/build_samples.py enrichment-dois` | 0 |
| 16 | `python3 -I datasets/scripts/fetch_openalex.py works --label api-2026-11-05 --max-dois 200 --doi-file datasets/build-records/phase-04b/openalex-request-dois.txt` (4 requests) | 0 |
| 17 | `python3 -I datasets/scripts/fetch_crossref.py --label api-2026-11-05 --max-dois 100 --doi-file datasets/build-records/phase-04b/crossref-request-dois.txt` (100 requests) | 0 |
| 18 | `python3 -I datasets/scripts/build_samples.py enrichment-stats --openalex-requested 200 --crossref-requested 100` | 1 (glob bug) |
| 19 | same after the fix | 0 |
| 20 | `grep -n ... test_datasets.py` (read) | 0 |
| 21 | `python3 -I datasets/scripts/build_samples.py dblp-spread` (identifier stats; unchanged) | 0 |
| 22 | `grep -n -v -E '^10\.[0-9]{4,9}/...' openalex-request-dois.txt` (no non-matching lines); `wc -l`; `ls` | grep 1 (no match, expected) |
| 23 | `grep ... spread-441.xml.prov.json` | 0 |
| 24 | `python3 -I datasets/scripts/raw_inventory.py openalex/api-2026-11-05 --summary` | 0 |
| 25 | `python3 -I datasets/scripts/raw_inventory.py crossref/api-2026-11-05/works --summary` | 0 |
| 26 | `raw_inventory.py ...` (listings for retrieved_at) | 0 |
| 27 | `grep -rh ... raw/openalex/api-2026-11-05 raw/crossref/api-2026-11-05` | 0 |
| 28 | `python3 -I datasets/tests/test_datasets.py` (124 OK) | 0 |
| 29 | `python3 -I datasets/scripts/build_samples.py enrichment-dois` (provenance record) | 0 |
| 30 | `python3 -I datasets/scripts/build_samples.py dblp-spread \| head -3` | 120 (broken pipe from head) |
| 31 | `python3 -I datasets/scripts/build_samples.py dblp-spread > scratchpad file` (unchanged) | 0 |
| 32 | `shasum -a 256 datasets/dataset-manifest.yaml` | 0 |
| 33 | `python3 -I datasets/tests/test_datasets.py` (124 OK) | 0 |
| 34 | `python3 -I datasets/scripts/build_samples.py enrichment-stats ...; git status --porcelain --untracked-files=all; ls` | 0 |
| 35 | `shasum -a 256 <17 files> > datasets/build-records/phase-04b/files.sha256` | 0 |
| 36 | `md5 -r <slice> <full dump>` | refused (fence) |
| 37 | `stat -f '%z %N' ...; cat files.sha256` | 0 |
| 38 | `grep -h ... sidecars; cat dblp-spread-counts.tsv` | 0 |
| 39 | `python3 -I datasets/scripts/build_samples.py dblp-spread` (after the TSV label fix; unchanged) then `... enrichment-dois` | 0, 0 |
| 40 | `python3 -I datasets/tests/test_datasets.py` (final: 124 OK, 0 skipped) | 0 |
| 41 | `grep -n skipped tests2.out` | 0 |
| 42 | `shasum -a 256 <17 files> > files.sha256; stat ...; git status ...` | 0 |

No `aws`, `sbt`, Hadoop, `git add`, `git commit`, or `git push` was run. Network went only to api.openalex.org (4 requests) and api.crossref.org (100 requests) through the fetch scripts.

## New or modified files (bytes, SHA-256; also in files.sha256)

| Path | Bytes | SHA-256 |
| --- | ---: | --- |
| datasets/samples/dblp/dblp-2026-10-03-spread-441.xml | 8,023,038 | 1b469517548a58be55f7459e3af8a3107bc67ff6a74da6d7027f22b15a5a1f33 |
| datasets/samples/dblp/dblp-2026-10-03-spread-441.xml.prov.json | 2,393 | ef6017472b48c06d4642cc4b1d87bb00fc984eab39b91318a47bb357f86e0039 |
| datasets/dataset-manifest.yaml | 67,553 | 50ef5b2e6ff97024e8affd0dbada9d83418e22b245b37500d1b4709366fd9014 |
| datasets/samples/SHA256SUMS | 812 | 30591e08f869c49758a61230597575d98654e0b70b58d52aacfe1885e833ed79 |
| datasets/build-records/samples-build.json | 451 | 51ba32250f28d6e193defc832068e56a8abdafb6bb53481e65f13833dfa92971 |
| datasets/scripts/build_samples.py | 38,707 | e2198056d0df36c471175be0200cad786a5bba99aed4b72084e032878976e0aa |
| datasets/scripts/dblp_xml.py | 5,581 | 9820441240727822ec9ed1686b88e89f2624a9458031aaa6b595e89722ab4802 |
| datasets/scripts/dslib.py | 14,410 | a1ff5a1bfc449ba7fce681fcf553404bf22670b3ef7efa0d041e7faa0a17521e |
| datasets/scripts/fetch_crossref.py | 3,599 | c2113b2125d223b99f3b051a057ee573f99bba89337d88c3ab0586f8b4dc6682 |
| datasets/scripts/fetch_openalex.py | 12,067 | 16e3ec80f74adf34ede76d6cfc04e5c03d1b5b2c2aaa4c6c128d99c73529ab9e |
| datasets/tests/test_datasets.py | 88,559 | 4c01aeed5ecdff2fd8a5f4a2affab3181a24d478c15e807381a0736f165cbab5 |
| datasets/schemas/provenance-sidecar.md | 3,393 | d4bd56e52b4963d5e3b3970c1f7cfa3ad1fd105f396782169a845a91af9bf79a |
| datasets/build-records/phase-04b/openalex-request-dois.txt | 527,960 | e9fc3121372e2a8af8635f1adb142682bbab0eb7bf2b5d5102889a57690ff965 |
| datasets/build-records/phase-04b/crossref-request-dois.txt | 132,142 | 0558393e2c2d0a6966f7b782bf2c6aa16074d4573c7d527010933881518e2a19 |
| datasets/build-records/phase-04b/enrichment-dois.prov.json | 1,612 | 6066be3357bfdcc26dcd4c4f39e682c768772a8e7a66afc5b8d9c73dc7b7df75 |
| datasets/build-records/phase-04b/dblp-spread-counts.tsv | 287 | 2f324695c3116df401181a855c92d031a48b159dd1a5b171e91c9672e8d73135 |
| datasets/build-records/phase-04b/enrichment-counts.tsv | 496 | 18de4dad8f17a8bd8063a9fd0a54cbfdb0bc22efe4a5c8f540577c15036448a8 |
| datasets/build-records/phase-04b/files.sha256 | 1,857 | not self-hashed |
| datasets/build-records/phase-04b/agent-report.md | this file | not self-hashed |

Input (unchanged, not committed): datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz, 1,107,081,001 bytes, SHA-256 20e45961bec5610dc07b8e932ccd27a2387534cfa12c92a24289fe873aebe969, MD5 cbd329100ea1bbb2873fa2f6d414ea00 (verified). The new raw API directories (not committed) are pinned by the inventory_sha256 values in section 3. MD5 of the new files was not computed (`md5` was refused).

Note: the provenance records carry git_commit a702c100e06599b603cd21925c91e1ac6e1a86eb with git_dirty true, because the changes are uncommitted. script_sha256 and dslib_sha256 identify the exact code. The fetch sidecars record the same fetch_openalex.py and fetch_crossref.py hashes as the table above.
