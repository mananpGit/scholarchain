# Schema notes: raw provenance sidecars (`<raw file>.prov.json`)

Owner: dataset-engineer. Describes the sidecar written next to every raw download and the sample build record.

Fields written by every fetcher through `dslib.write_sidecar` (current script revisions):

- `file`, `bytes`, `sha256`: the raw file name, size, and SHA-256 of its exact bytes.
- `source_url` (credentials redacted), `retrieved_at` (UTC), `user_agent`, `dataset_id`, `source_type`
  (lowercase core SourceType wire value), `license`, plus per-fetcher request fields.
- `script`: repository-relative path of the fetcher.
- `script_sha256`: SHA-256 of that fetcher file at run time. `null` only if the file could not be read.
- `dslib_sha256`: SHA-256 of `datasets/scripts/dslib.py` at run time.
- `git_commit`: 40-hex `HEAD` commit, or `null` if git is unavailable, the tree is not a repository, or it
  has no commit. Never guessed.
- `git_dirty`: `true` if `git status --porcelain` is non-empty (including untracked files), `false` if
  clean, `null` if unknown. When `true`, `script_sha256` and `dslib_sha256` are the exact-code identifiers.
- OpenAlex snapshot files additionally: `expected_bytes` and `size_verified_against_manifest: true`
  (a file is kept only if its size equals the snapshot manifest `content_length`).

Legacy sidecars: the sidecars that existed on 2026-10-29 were written by an older, unrecorded script
revision. They lack `script_sha256`, `dslib_sha256`, `git_commit`, and `git_dirty`, and several carry
uppercase `source_type` labels (`DBLP`, `OPENALEX`, `CROSSREF`, `ROR`). They are write-once evidence and
are not edited. `dataset-manifest.yaml` marks their `acquisitions` entries `script_revision: legacy-unrecorded`.
Consumers must treat `source_type` case-insensitively for these files.

Derived-sample sidecar (phase 4b): `datasets/samples/dblp/dblp-2026-10-03-spread-441.xml.prov.json`, written by
`build_samples.py dblp-spread`. It is not a sample and is excluded from `samples/SHA256SUMS`. Fields:

- `stage`, `script`, `script_sha256`, `dslib_sha256`, `git_commit`, `git_dirty`: as above.
- `input_dataset_id`, `input_snapshot`, `input_uri`, `input_sha256`, `input_md5`,
  `input_md5_verified_against_published` (MD5 compared with the published `.md5` file), `input_bytes`,
  `input_decompressed_chars`, `input_trailing_chars`, `input_records_by_tag`, `input_journal_articles`.
- `output_uri`, `file`, `sha256`, `bytes` of the slice; `seed`, `rate`, `method`.
- `records_in` (complete records scanned), `records_selected`, `records_out`, `records_rejected`, `rejected_keys`.
- `output` (slice statistics, equal to the manifest's `slice_statistics`), `output_offset_deciles`
  (selected records per tenth of the decompressed text), `built_on` (UTC date).

DOI request-list record: `datasets/build-records/phase-04b/enrichment-dois.prov.json` holds `stage`, script
revision fields, `seed`, `target`, `crossref_cap`, `method`, `inputs` and `outputs` (repository-relative `uri`
and `sha256`, plus `records` for outputs), `counts`, and `records_rejected`.

Sample build record: `datasets/build-records/samples-build.json` holds `script`, `script_sha256`,
`dslib_sha256`, `git_commit`, `git_dirty`, `seed`, `last_stage`, and `samples_sha256sums_sha256`
(the SHA-256 of `datasets/samples/SHA256SUMS`). It lives outside `samples/` so it does not change the
sample set or its checksums.
