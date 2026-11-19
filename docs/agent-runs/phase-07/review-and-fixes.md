# Phase 7 review rounds and fixes

All reviews were read-only by code-reviewer. Fixes were made by the owning agent. "Revert proof" means the agent showed the new test fails with the fix removed.

| Round | Trigger | Findings | Outcome |
|---|---|---|---|
| R-1 storage code | first full review | REQUEST CHANGES. M1 stale RunLedger entry (lease takeover), M2 batch retry, M3 fake parity, M4 sort order and GSIs, M5 Parquet TOCTOU (private copies), M6 S3-direct read path removed, M7 metadata drift and partial reports; m1–m12 | fixed |
| R-2 | re-review | N1 lease ownership on finish, N2 systemic stop, N3 temp cleanup, N4 UNION/comments in read guard, N5 team pointer checks, N6 GSI consistency docs, N7 row counts | fixed |
| R-3 | re-review | F1 comment bypass, F2 false systemic stop, F3 0700 dir recreation, F4 HeadObject 403 mapping | fixed; APPROVE |
| T-1 Terraform | review | M1 integration suite deleted S3 objects without permission (now: no S3 deletes, 1-day lifecycle on `logs/storage-it/`); m1–m11; N1 narrower integration DynamoDB grant | fixed; APPROVE |
| D-1 DynamoDB Local (human run) | DockerTest 17/19, KeyValueContract:45/:72 | `num(Double)` wrote "1.0", DynamoDB returns "1", so a raw-map compare saw Updated, not Unchanged | numbers canonicalised in adapter, fake and hash; R1–R5 hardening (range limits, set/binary types refused, hash note); DockerTest 22/22; APPROVE |
| L-1 live IT (human run) | `sts` module missing for a role profile | added `sts` (storage Runtime only, excluded from rag and services, enforced by check), plus an early guard | APPROVE |
| L-2 live IT | S3 Vectors first write `(None, 0)` | writer turned a refusal of every vector (below the split size) into per-vector rejections; now reported as a failure (revert proof); MINOR-1/2/3/6/7 (clue output, `fieldList` in errors, key-only GetVectors read as absent, non-AKIA fake keys, `sts` classpath test) | APPROVE |
| L-3 live IT | AWS: "Empty arrays are not allowed in metadata (fieldList: vectors[0].metadata)" | empty lists omitted and read back as none; fake and in-process endpoint refuse `[]` like AWS; documented metadata rules enforced (revert proof: 11 of 45 tests fail) | APPROVE |
| L-4 | follow-up minors | distance metric from index spec (revert proof); stale comment | APPROVE |

## Contract changes the human approved
- A missing list key in S3 Vectors metadata means "no values". The VectorSuite contract test no longer requires `topicIds` and `institutionIds`. Every other required-key and malformed-value check was kept or made stricter.
- `VectorBatchWriter` takes a `VectorIndexSpec`. `VectorWriteReport.failure` is set when every vector sent (at least 2) is refused.

## Secret scan (working tree)
- Scan of the working tree, excluding `.env*`, tfstate, tfvars, `.pem`, `.terraform/`, `target/` and `.git/`. Two AKIA-shaped fake keys were found in tests and replaced.
- Account-ID-shaped values are AWS documentation placeholders only.
- Git history was not scanned (PENDING, gitleaks by the human).