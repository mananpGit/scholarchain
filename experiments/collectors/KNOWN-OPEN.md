# KNOWN OPEN: experiment publishing and redaction (Phase 15)

Owner: experiment-engineer. Each item below was recorded as KNOWN OPEN by the G1 round-3 review.
That review approved the code with no blocking finding. Under the human's stopping rule these
items are recorded here and get no further code change in this phase. The suggested hardening
is the reviewer's.

## K1: `--check-derived` trusts every sha256 under `--raw-root` and the derived folders

- Where: experiments/collectors/publish_raw.py:615-619 (`check_derived`: `HA.file_hashes(raw_root, *dirs)`), together with experiments/analysis/**.
- Problem:
  - check_derived accepts a derived "sha256" when it equals the sha256 of any file under `--raw-root` or the derived folders.
  - No derive script refuses an `originals/` path.
  - So suppose a derivation is run over `.../output/originals/...` and `--check-derived` is then run with `--raw-root <data root>/.../output`, which also contains `originals/`. Plain hashes of unredacted originals would then pass the check.
  - `--check-derived` runs only the hex check, not the text leak rules of redact.py.
- Operator rule until hardened (in every manifest's post-window publish step): run `--check-derived` with `--raw-root` pointing at `experiments/results/raw` (published) or at a data-root `.../output/raw` folder. Never point it at an `.../output` folder, which also holds `originals/`.
- Suggested hardening:
  - Refuse a `--raw-root` or a derive `--raw` path that has an `originals` path component.
  - Refuse one that is not `experiments/results/raw` or `.../output/raw`.
  - Run the text leak rules on derived folders as well.

## K2: `redacted_sha256` and `hmac_sha256_original` are not verified

- Where: experiments/collectors/hex_allowlist.py:124-133 (KEY_FORMS: `redacted_sha256`, `hmac_sha256_original` and the other keyed fields).
- Problem:
  - The allowlist accepts any 64-hex value under these keys, as long as it is in a redaction record.
  - It does not check that `redacted_sha256` equals the sha256 of the published file the entry lists.
  - It does not recompute `hmac_sha256_original` from the original in the data root under the key.
- Suggested hardening:
  - Compare `redacted_sha256` with the sha256 of the listed file in the run.
  - Recompute `hmac_sha256_original` from `<output>/originals/<id>/<run>/<path>` with the data-root key, and refuse a mismatch.

## K3: sweep row 9 (manifestChecksum) wording for A and B

- Where: the sweep table, row 9, in the G1 round-3 report.
- Correction:
  - For H, manifestChecksum is the sha256 of the committed datasets/dataset-manifest.yaml (PipelineDriver.scala:54).
  - For A and B, Spark copies manifestChecksum from the Phase 5 entity-resolution provenance (Round1GraphBuild.scala:157), so it may belong to an older committed version of the dataset manifest.
  - Either way it is a public value: it is in public_values() if it equals the current file's hash; otherwise the hex check refuses it. It is never leaked.
- Suggested hardening: add the sha256 of every committed version of datasets/dataset-manifest.yaml (read-only git) to public_values(), so that an older value is recognised rather than refused.

## K4: questionSha256 recognises only `parameters.question` and `parameters.questions`

- Where: experiments/collectors/hex_allowlist.py:103-107 (`_question_sha_ok`).
- Problem: a question held under any other parameter key fails the check. This fails closed: the value is refused, not leaked.
- Suggested hardening: list the question keys of every manifest explicitly, or read them from a declared manifest field.

## Also an operator rule (not a code item)

- No `--accept-hex` for any checksums-run*.txt or log place without a reviewed acceptance entry (run, path, pos, hmac, count).
