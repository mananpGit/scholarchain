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

Sample build record: `datasets/build-records/samples-build.json` holds `script`, `script_sha256`,
`dslib_sha256`, `git_commit`, `git_dirty`, `seed`, `last_stage`, and `samples_sha256sums_sha256`
(the SHA-256 of `datasets/samples/SHA256SUMS`). It lives outside `samples/` so it does not change the
sample set or its checksums.
