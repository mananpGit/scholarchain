# ScholarChain bounded AWS integration runbook (test-engineer)

Status: A0-A4 run by the human (REAL-AWS); A5 run once before the vector-target gate was added; section B not run (needs Phase 12 resources). Every result produced by following this runbook is labelled **REAL-AWS**.
No agent runs any step. A human runs each step outside Claude Code, with an approved profile.

Placeholders (fill locally, never commit real values):

| Placeholder | Meaning |
| --- | --- |
| `<READONLY_PROFILE>` | the approved read-only AWS profile (no write, no secret read) |
| `<BOUNDED_WRITE_PROFILE>` | the profile already approved for the storage bounded integration suite (Phase 7) |
| `<REGION>` | the deployment region |
| `<CONFIG_FILE>` | the external ScholarChain HOCON file used for the Phase 8 live runs |
| `<VECTOR_BUCKET>` | the S3 Vectors bucket holding the five Phase 8 indexes |
| `<RUNTIME_BUCKET>` | the runtime S3 bucket (`storage.s3.bucket`) holding the `semantic-context/` text objects |
| `<METRIC_TABLE>` | the ResearcherMetricCache table |
| `<PROBE_RESEARCHER_ID>` | one `res:` ID from the Phase 6 export (no personal data) |
| `<SERVICE_URL>` | the Phase 12 service base URL (https) |
| `<API_KEY_FROM_SECRETS_MANAGER>` | read by the human from Secrets Manager into a shell variable, never pasted into a file |
| `<LOG_GROUP>` | the service's CloudWatch log group (Phase 12) |
| `<QUERY_AUDIT_TABLE>` | the Phase 12 QueryAudit table |
| `<EVIDENCE_DIR>` | a local folder the human chooses for this run's evidence, outside the repository until reviewed |

General rules:

- `sbt check` never runs any of this. The read-only suite lives in `tests/src/it/scala/scholarchain/tests/aws/ReadOnlyAwsSuite.scala` (configuration `It` of the `tests` project). `check` compiles and format-checks it, and does not run it.
- The AWS gate for the `tests` project is shared: every AWS-touching suite in `tests/` extends `scholarchain.tests.aws.AwsGuardedSuite` (`tests/src/test/scala/scholarchain/tests/aws/AwsGuardedSuite.scala`). Unless `SCHOLARCHAIN_TESTS_AWS_IT` is exactly `1`, it turns every test into a skip before the test body runs, so no configuration is read and no client is built. This holds for `sbt It/test` from the root, `sbt tests/It/test`, and an IDE. LOCAL check: `AwsGateSuite` (run by `sbt check`) tests the gate and fails if any suite under `tests/src/it/scala` does not extend the guard.
- Build-level filter (second layer, build-engineer, `itGateSettings` in `build.sbt` and `project/ItGate.scala`): unless `SCHOLARCHAIN_TESTS_AWS_IT` is exactly `1` in the environment of the sbt process when the task runs, sbt filters out every `tests/It` suite, so `sbt tests/It/test` and `sbt It/test` from the root run no `tests` It suite, make no AWS call, and exit 0. sbt then logs `tests/It: SCHOLARCHAIN_TESTS_AWS_IT is not 1; skipping all AWS integration suites`. `storage/It` has the same filter on `SCHOLARCHAIN_STORAGE_IT` (log line `storage/It: SCHOLARCHAIN_STORAGE_IT is not 1; skipping all AWS integration suites`). The in-suite `AwsGuardedSuite` guard stays in place for runs outside sbt (for example an IDE). If you intended an AWS run and see that log line, the variable did not reach sbt: fix the command and re-run; do not record the run as PASS.
- Credentials come only from the AWS SDK default chain (`AWS_PROFILE`). The suite names no profile, key, account, ARN or endpoint.
- Before each step, run `aws sts get-caller-identity --profile <PROFILE>` and check the role is the expected one. Do not save its output, because it contains the account ID.
- After each step, redact account IDs, ARNs and bucket names from saved output before it leaves `<EVIDENCE_DIR>`.

---

## Section A: runnable now (resources from Phases 7 and 8)

What exists, per `docs/agent-runs/phase-07/final-report.md` and `docs/agent-runs/phase-08/final-report.md`:

- S3 Vectors: five indexes (`researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`, `collaboration-path-v1`, `topic-institution-summary-v1`), 17,429 vectors, model version `voyage:voyage-4-lite:1024`.
- S3: the runtime bucket with the `semantic-context/` text objects.
- DynamoDB: RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry, ResearcherMetricCache. The Phase 9 report says ResearcherMetricCache may be empty live.
- Not available: Neptune (destroyed after the Phase 7 burst), the QueryAudit table, the service API-key secret, the deployed service.

**Estimated total cost of section A: well under USD 0.01.** A1 to A4 make 5 GetIndex (A1), 10 QueryVectors of topK 3 (5 in A2, 5 in A3), 5 GetVectors requests of at most 6 keys each (A2: the at most 3 hit keys, each listed twice), at most 15 size-capped S3 GetObject (A3) and at most 1 DynamoDB GetItem (A4). If A5 is run, it adds at most 10 items per store. These counts come from the code. The price is an estimate from public list prices, not a measurement. Confirm it in Cost Explorer after the run. No embedding or model call is made, so Voyage and Anthropic cost is zero.

Common command prefix for A1 to A4 (one line in practice):

```sh
SCHOLARCHAIN_TESTS_AWS_IT=1 \
AWS_PROFILE=<READONLY_PROFILE> AWS_REGION=<REGION> \
SCHOLARCHAIN_CONFIG_FILE=<CONFIG_FILE> \
SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION=voyage:voyage-4-lite:1024 \
SCHOLARCHAIN_TESTS_AWS_PROBE_RESEARCHER_ID=<PROBE_RESEARCHER_ID> \
sbt -Dsbt.server.autostart=false -batch "tests/It/testOnly scholarchain.tests.aws.ReadOnlyAwsSuite" \
  2>&1 | tee <EVIDENCE_DIR>/readonly-aws-suite.log
```

`SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION` is **required** when `SCHOLARCHAIN_TESTS_AWS_IT=1`: test `A0` and test `A2` fail with a message naming the variable if it is unset or blank. `SCHOLARCHAIN_TESTS_AWS_PROBE_RESEARCHER_ID` is optional (A4 is skipped without it).

Evidence for A0 to A4: `<EVIDENCE_DIR>/readonly-aws-suite.log` plus the JUnit file `tests/target/test-reports/TEST-scholarchain.tests.aws.ReadOnlyAwsSuite.xml`, copied to `<EVIDENCE_DIR>`. Label both REAL-AWS. Record the exit code. Before reading the results, check the log does not contain `tests/It: SCHOLARCHAIN_TESTS_AWS_IT is not 1; skipping all AWS integration suites`; if it does, nothing ran (exit 0 with no tests), and the run is not evidence.

### A0. Required inputs (no AWS call)

- Proves: `SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION` is set and not blank, so A2's model-version check cannot be skipped by omission.
- Prerequisites: none beyond the common prefix.
- Command: the common prefix (test `A0 ...`).
- Expected: PASS. A FAIL means the variable is missing; set it and re-run.
- Cost risk: none (no AWS call).
- Cleanup: none.

### A1. S3 Vectors index shape (requirement 11, configuration drift)

- Proves: each configured index exists, and its dimension and distance metric equal the configuration. A missing or re-created index with another shape fails.
- Prerequisites: read-only profile with `s3vectors:GetIndex` on the five indexes. The configuration names the bucket and indexes (`SCHOLARCHAIN_S3_VECTORS_BUCKET=<VECTOR_BUCKET>`, `SCHOLARCHAIN_S3_VECTORS_INDEX_*`, or `<CONFIG_FILE>`).
- Command: the common prefix (test `A1 ...`).
- Expected: PASS for all five indexes.
- Cost risk: negligible (5 control-plane reads).
- Cleanup: none (read-only).

### A2. Stale model versions and duplicate keys at query time (requirement 11, live counterpart of the LOCAL finding)

- Proves, per index, for a sample only: the query for one locally built probe vector returns at least one hit (0 hits fails, so the check is never vacuous); the at most 3 hits decode; the sampled hits all carry one embedding model version, and it equals `SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION`; hit keys are unique; and one GetVectors request listing each hit key twice (at most 6 keys) returns each key once.
- Does not prove: that every vector in an index has one model version. It samples the top 3 hits of one probe vector; stale vectors elsewhere in the index are not seen. A full check would need ListVectors over the whole index, which Phase 8 found the loader role lacks, and which is outside the bounded profile.
- Prerequisites: `s3vectors:QueryVectors` and `s3vectors:GetVectors` on the five indexes, and `SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION` set (required). This test does not need ListVectors.
- Command: the common prefix (test `A2 ...`).
- Expected: PASS. A failure naming "mixed versions" or "stale or unexpected model version" is the live form of the LOCAL finding in `RagAdversarialSuite` test 11. Route it to rag-engineer (query-time check) and storage-engineer (ingest). A failure naming "returned 0 hits" means the index is empty or the probe found nothing; route to storage-engineer.
- Cost risk: negligible (5 queries, 5 GetVectors requests of at most 6 keys each).
- Cleanup: none.

### A3. Text objects match their hashes, within the 64 KiB cap (requirements 10 and 11)

- Proves: for the at most 3 hits of the probe query per index (0 hits fails), every hit's metadata decodes (each decode failure is counted and the test fails, naming the keys), every `textUri` lies in the configured runtime bucket, the object exists, is read with `getAtMost(64 KiB)`, and its SHA-256 equals the vector's `textSha256`. Missing, oversized or edited text fails.
- Prerequisites: `s3:GetObject` on `<RUNTIME_BUCKET>/semantic-context/*` (read-only profile). `SCHOLARCHAIN_S3_BUCKET=<RUNTIME_BUCKET>` or `<CONFIG_FILE>`.
- Command: the common prefix (test `A3 ...`).
- Expected: PASS. A "not in the configured runtime bucket" failure means the configuration and the Phase 8 `textUri` values disagree.
- Cost risk: at most 15 GET requests of at most 64 KiB each.
- Cleanup: none.

### A4. One ResearcherMetricCache read (requirements 10 and 15, request-path client)

- Proves: the request-path DynamoDB client, with request-path timeouts and retry budget, reads one item and returns a typed result. Absent is a pass, because the table may be empty live. A thrown exception or an untyped failure fails.
- Prerequisites: `dynamodb:GetItem` on `<METRIC_TABLE>`. `SCHOLARCHAIN_DYNAMODB_TABLE_RESEARCHER_METRIC_CACHE=<METRIC_TABLE>` or `<CONFIG_FILE>`. The test is skipped when `SCHOLARCHAIN_TESTS_AWS_PROBE_RESEARCHER_ID` is unset.
- Command: the common prefix (test `A4 ...`).
- Expected: PASS (item or absent).
- Cost risk: one on-demand read.
- Cleanup: none.

### A5. Optional: existing bounded storage suite, conditional writes (requirements 16 and 18)

- Proves (existing storage-engineer suite `modules/storage/src/it/scala/scholarchain/storage/it/BoundedAwsIntegrationSuite.scala`): S3 immutable writes are hash-idempotent, and the DynamoDB run-ledger lifecycle and an artifact behave as tested. An identical replay is Unchanged, and different content under the same key is a conditional-write Conflict. When a vector target is given (below), the S3 Vectors test also proves the target index matches the ResearcherProfile spec, 3 test vectors are written, an identical replay skips all 3, and a `sourceDataset = storage-it` filtered query finds them.
- Prerequisites: `<BOUNDED_WRITE_PROFILE>`, the same profile the Phase 7 run used. Run it only with explicit human approval for writes. The run tag is `it-<8 hex>`, generated per run. This step WRITES, at most 10 items per store:
  - S3: 3 objects for the S3 test and, if the S3 Vectors test runs, 3 vector text objects, all under `logs/storage-it/<RUN_TAG>/` in `<RUNTIME_BUCKET>`.
  - DynamoDB: run-ledger and artifact items in RunLedger and ArtifactRegistry only.
  - S3 Vectors: 3 test vectors with model version `fake-deterministic`, only if a vector target is given.
- S3 Vectors target. Set exactly one of:
  - `SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX=<TEST_VECTOR_INDEX>` (preferred): a dedicated test index in `<VECTOR_BUCKET>`. It must already exist (created through Terraform, never by the suite) with the ResearcherProfile spec (the configured dimension and distance metric), and it must not be one of the five configured runtime indexes. The suite fails the S3 Vectors test if it names a runtime index.
  - `SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1`: an explicit opt-in to write the 3 test vectors into the LIVE ResearcherProfile runtime index (`researcher-profile-v1`). The log prints a WARNING line. Use this only if no test index exists and the human accepts that, until cleanup, the live index holds 3 `fake-deterministic` vectors.
  - Neither: the S3 Vectors test is skipped with a message naming both variables; the S3 and DynamoDB tests still run.
  - If both are set, the dedicated index is used and the opt-in is ignored.
  - Alternative spelling as sbt JVM system properties: the build forwards `-Dscholarchain.it.vectorIndex=<TEST_VECTOR_INDEX>` and `-Dscholarchain.it.allowLiveIndexWrites=true` to the forked storage It JVM when they are given on the sbt command line (for example `sbt -Dsbt.server.autostart=false -Dscholarchain.it.vectorIndex=<TEST_VECTOR_INDEX> -batch storage/It/test`). A property that is not set is not forwarded. The suite reads the environment variable first: `SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX` takes precedence over `-Dscholarchain.it.vectorIndex`, and the live opt-in is on if either `SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1` or `-Dscholarchain.it.allowLiveIndexWrites=true` is given (the property needs exactly `true`, the variable exactly `1`). The same runtime-index refusal and precedence rules apply to both spellings.
  - Without `SCHOLARCHAIN_STORAGE_IT=1`, sbt filters out every storage It suite and logs `storage/It: SCHOLARCHAIN_STORAGE_IT is not 1; skipping all AWS integration suites`; no write happens regardless of the vector target settings.
- Command (dedicated test index form; for the live opt-in replace the `SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX` line with `SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1 \`, and to skip S3 Vectors drop the line):

  ```sh
  SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=<BOUNDED_WRITE_PROFILE> AWS_REGION=<REGION> \
  SCHOLARCHAIN_CONFIG_FILE=<CONFIG_FILE> \
  SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX=<TEST_VECTOR_INDEX> \
  sbt -Dsbt.server.autostart=false -batch storage/It/test 2>&1 | tee <EVIDENCE_DIR>/storage-it.log
  ```

  Do not set `SCHOLARCHAIN_STORAGE_IT_NEPTUNE`, because Neptune does not exist.
- What the log shows (copy these lines into the evidence notes, with bucket names redacted):
  - before the write: `storage-it: runTag=<RUN_TAG> index=<index> vector keys to write: <KEY_1>, <KEY_2>, <KEY_3>`. It is printed before any vector is sent, so a killed JVM still leaves the keys in the log;
  - for each index after the suite: `cleanup: s3vectors <index> 3 keys (runTag <RUN_TAG>)`, then either `cleanup: s3vectors <index> verified, no test vector left` or `cleanup: FAILED: DeleteVectors left <n> test vector(s) in index <index> (runTag <RUN_TAG>): <keys>; remove these exact keys by hand`. In the second case the suite FAILS (afterAll reports the cleanup failure);
  - `cleanup: dynamodb <table> <key>` for each DynamoDB item deleted;
  - `no S3 delete: <n> objects under logs/storage-it/<RUN_TAG>/ expire by lifecycle`.
- Expected: S3 and DynamoDB tests PASS; the S3 Vectors test PASSES (target given) or is SKIPPED (no target); the Neptune test is skipped; the log has the `verified, no test vector left` line for each index written.
- Cost risk: under USD 0.01 (at most 10 small items per store, 3 vectors, a few S3 Vectors reads for the cleanup check).
- Cleanup:
  - DynamoDB: the suite's `afterAll` deletes exactly the items it created (RunLedger and ArtifactRegistry). Read-only confirmation: `aws dynamodb get-item --profile <READONLY_PROFILE> --table-name <TABLE> --key '<KEY JSON from the cleanup: dynamodb line>'` returns no `Item`.
  - S3 Vectors: the suite's `afterAll` deletes exactly the logged keys with DeleteVectors and then checks them with GetVectors (up to 3 reads, one second apart). Read-only confirmation by the human:

    ```sh
    aws s3vectors get-vectors --profile <READONLY_PROFILE> --region <REGION> \
      --vector-bucket-name <VECTOR_BUCKET> --index-name <INDEX_FROM_LOG> \
      --keys <KEY_1> <KEY_2> <KEY_3> --no-return-data --no-return-metadata \
      > <EVIDENCE_DIR>/a5-vectors-after.json
    ```

    Expected: the `vectors` list is empty. Any key returned is a leftover; deleting it is a human action (not done by any agent), using the exact keys from the log.
  - S3: **nothing is deleted.** The integration role has no `s3:DeleteObject`, and the suite never deletes S3 objects. The objects under `logs/storage-it/<RUN_TAG>/` expire through the bucket's 1-day lifecycle rule for `logs/storage-it/`. Until then `aws s3api list-objects-v2 --profile <READONLY_PROFILE> --bucket <RUNTIME_BUCKET> --prefix logs/storage-it/<RUN_TAG>/` still lists them; that is expected, not a cleanup failure. After the expiry (allow up to a further day for lifecycle processing) the same read-only listing is empty.
- Earlier A5 run (before this change). That run had no vector-target gate and wrote its 3 test vectors into the LIVE ResearcherProfile index. The human should check, read-only, that its 3 run-tagged storage-it keys are absent:
  - take `<EARLIER_RUN_TAG>` and the three keys from that run's saved log, then run the `get-vectors` command above with `--index-name researcher-profile-v1` and those keys, saving to `<EVIDENCE_DIR>/a5-earlier-run-vectors.json`. Expected: an empty `vectors` list;
  - if that log does not list the keys, record that the check could not be made from the log and ask storage-engineer, through the orchestrator, how to derive the keys from the run tag; do not guess keys;
  - if any key remains, deleting it from the live index is a human action, by exact key only. No agent deletes it.
  - The storage design notes say `semantic-context/storage-it/` is no longer used, which suggests earlier runs wrote test texts there, outside the expiring prefix. A read-only `aws s3api list-objects-v2 --profile <READONLY_PROFILE> --bucket <RUNTIME_BUCKET> --prefix semantic-context/storage-it/ --max-items 20` shows whether any remain. Removing them is a human decision.

### Not live-testable in section A, and why

- S3 Vectors throttling (requirement 17): inducing throttling needs burst traffic beyond the bounded profile. Evidence stays LOCAL/FIXTURE: `S3VectorStoreSuite`, `VectorSuite`, `PagedCallBoundSuite` and `RagAdversarialSuite` test 17. A throttle seen by chance in A2 is recorded, not provoked.
- Neptune timeout (requirement 15): no cluster. See B1.
- DynamoDB conditional conflict on QueryAudit: no table. See B2.

---

## Section B: needs Phase 12 Terraform resources

Every item here waits for the infra-engineer Phase 12 plan, a human-run apply, and a deploy-engineer `/deploy` to `dev` or `staging`. Live Neptune use is a human-approved burst (create, load, test, destroy), as in Phase 7. Section B test code that calls AWS through the JVM is not written yet. It will be added under `tests/src/it/scala/scholarchain/tests/aws/` and must extend the shared `AwsGuardedSuite` (gate `SCHOLARCHAIN_TESTS_AWS_IT=1`; `AwsGateSuite` fails otherwise), so `sbt check` still never runs it. Until then, B uses read-only `curl` and AWS CLI calls against the deployed service.

Common shell setup (the key stays in a shell variable and is never written to a file):

```sh
export SC_URL=<SERVICE_URL>
read -s SC_KEY   # paste <API_KEY_FROM_SECRETS_MANAGER>; never echo it
```

### B1. Neptune timeout and catalogue templates (requirement 15)

- Proves: (a) each storage catalogue template runs read-only against live Neptune. (b) When a graph call exceeds its configured timeout, the API answers 504 `GRAPH_TIMEOUT` (or 502 or 503) within the configured graph call timeout plus one second, with fixed text and no SDK message.
- Prerequisites: a Neptune burst cluster, loaded from the Phase 6 export. The runtime role has only `neptune-db:ReadDataViaQuery`. For (b), a staging revision whose `scholarchain.storage.request-path.call-timeout` and `scholarchain.services` graph call timeout are set to their configured minimum in the config file. That is a deploy-engineer change, not an ad-hoc mutation.
- Commands:
  - (a) `SCHOLARCHAIN_STORAGE_IT=1 SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1 AWS_PROFILE=<BOUNDED_WRITE_PROFILE> SCHOLARCHAIN_CONFIG_FILE=<CONFIG_FILE> sbt storage/It/test 2>&1 | tee <EVIDENCE_DIR>/neptune-it.log` (through the approved tunnel).
  - (b) `curl -s -o <EVIDENCE_DIR>/b1-neighbors.json -w '%{http_code} %{time_total}\n' -H "X-API-Key: $SC_KEY" "$SC_URL/v1/graph/nodes/<PROBE_RESEARCHER_ID>/neighbors?depth=2&limit=100"`
- Expected: (a) PASS. (b) 200 within the timeout on a healthy cluster. On the minimum-timeout revision, 504 `GRAPH_TIMEOUT`, and the body contains none of `Read timed out`, `MATCH` or `Exception`.
- Cost risk: high relative to section A. Phase 7 needed about 55 minutes of db.t4g.medium per burst. The human approves cost before the cluster is created.
- Cleanup: destroy the burst with the Phase 7 checklist (`infra/scripts/cleanup/neptune-burst-destroy-checklist.md`), run by a human. Roll the minimum-timeout revision back with `/rollback`.

### B2. QueryAudit create-once and conditional-write conflict (requirements 16 and 18)

- Proves: every answered query writes exactly one QueryAudit item. A retried request with the same Idempotency-Key replays without a second workflow run or audit write. `auditAvailable` in explain is true.
- Prerequisites: the QueryAudit table, `SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT=<QUERY_AUDIT_TABLE>` on the service, the runtime role with PutItem and GetItem on it only, the LLM and embedding keys in Secrets Manager.
- Commands:

  ```sh
  curl -s -D <EVIDENCE_DIR>/b2-h1.txt -o <EVIDENCE_DIR>/b2-r1.json -H "X-API-Key: $SC_KEY" \
    -H 'Content-Type: application/json' -H 'Idempotency-Key: rb-b2-0001' \
    -d '{"question":"How many publications does <A RESEARCHER NAME> have?"}' "$SC_URL/v1/query"
  curl -s -D <EVIDENCE_DIR>/b2-h2.txt -o <EVIDENCE_DIR>/b2-r2.json -H "X-API-Key: $SC_KEY" \
    -H 'Content-Type: application/json' -H 'Idempotency-Key: rb-b2-0001' \
    -d '{"question":"How many publications does <A RESEARCHER NAME> have?"}' "$SC_URL/v1/query"
  curl -s -o <EVIDENCE_DIR>/b2-conflict.json -w '%{http_code}\n' -H "X-API-Key: $SC_KEY" \
    -H 'Content-Type: application/json' -H 'Idempotency-Key: rb-b2-0001' \
    -d '{"question":"A different question"}' "$SC_URL/v1/query"
  aws dynamodb get-item --profile <READONLY_PROFILE> --table-name <QUERY_AUDIT_TABLE> \
    --key '{"requestId":{"S":"<queryId from b2-r1.json>"}}' --projection-expression requestId \
    > <EVIDENCE_DIR>/b2-audit.json
  ```

- Expected: the second response carries `Idempotent-Replayed: true` and the same `queryId`. The third is 409 `IDEMPOTENCY_KEY_CONFLICT`. The audit item exists once. `GET /v1/explain/<queryId>` has `auditAvailable: true`.
- Cost risk: two Anthropic calls and one Voyage embedding call for the first request only (a few cents at most), plus three DynamoDB writes or reads.
- Cleanup: none. Audit items are create-once records with a TTL, and deleting them is a human decision.

### B3. API authentication, authorisation, malformed bodies and timeouts (requirement 19)

- Proves: the deployed service behaves like the LOCAL suites (`AuthAndHealthSuite`, `QueryApiSuite`, `ServicesAdversarialSuite` 19). Missing and wrong keys give the same 401. Two keys give 401. Full-width keys give 401. Invalid JSON and invalid UTF-8 give 400. An oversized body gives 413. Traversal IDs give 400 or 404. `/healthz` and `/readyz` need no key.
- Prerequisites: the deployed service and the API-key secret.
- Commands (each prints only the status code):

  ```sh
  curl -s -o /dev/null -w '%{http_code}\n' -X POST -H 'Content-Type: application/json' -d '{"question":"x"}' "$SC_URL/v1/query"
  curl -s -o /dev/null -w '%{http_code}\n' -X POST -H 'X-API-Key: rb-wrong-key-0123456789' -H 'Content-Type: application/json' -d '{"question":"x"}' "$SC_URL/v1/query"
  curl -s -o /dev/null -w '%{http_code}\n' -X POST -H "X-API-Key: $SC_KEY" -H 'Content-Type: application/json' --data-binary $'{"question":"\xc3\x28"}' "$SC_URL/v1/query"
  curl -s -o /dev/null -w '%{http_code}\n' -H "X-API-Key: $SC_KEY" "$SC_URL/v1/evidence/..%2F..%2Fetc%2Fpasswd"
  curl -s -o /dev/null -w '%{http_code}\n' "$SC_URL/healthz"
  ```

  Save the status lines to `<EVIDENCE_DIR>/b3-status.txt`.
- Expected: 401, 401, 400, 400 or 404, 200.
- Cost risk: none beyond request handling (no workflow runs).
- Cleanup: none.

### B4. Logging redaction in CloudWatch (requirement 20)

- Proves: the wrong key, a marker in the question, and exception text never reach the service logs. This is the live counterpart of `ServicesAdversarialSuite` test 20.
- Prerequisites: B3 run with the wrong key `rb-wrong-key-0123456789`, and one query whose question contains the marker `RBPII7731`. The log group exists. Use the read-only profile with `logs:FilterLogEvents`.
- Command:

  ```sh
  aws logs filter-log-events --profile <READONLY_PROFILE> --log-group-name <LOG_GROUP> \
    --start-time <EPOCH_MS_BEFORE_B3> --filter-pattern '"rb-wrong-key-0123456789"' --max-items 5 \
    > <EVIDENCE_DIR>/b4-key.json
  aws logs filter-log-events --profile <READONLY_PROFILE> --log-group-name <LOG_GROUP> \
    --start-time <EPOCH_MS_BEFORE_B3> --filter-pattern '"RBPII7731"' --max-items 5 \
    > <EVIDENCE_DIR>/b4-pii.json
  ```

  Searching for the real key value is not done: it would put the key in shell history and in CloudWatch query logs.
- Expected: zero events in both files.
- Cost risk: CloudWatch Logs query on a small window, negligible.
- Cleanup: none.

### B5. Readiness without the audit store, and configuration omissions (requirement 21)

- Proves: a revision without `SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT` reports not ready, and `POST /v1/query` returns 503 `AUDIT_UNAVAILABLE` before any model call. A revision without `SCHOLARCHAIN_SERVICES_API_KEY_SECRET_ID` fails startup with an error naming the key and no value.
- Prerequisites: a staging revision deployed by deploy-engineer for this check only.
- Commands: `curl -s -w '%{http_code}\n' "$SC_URL/readyz"` and one authenticated POST. For the startup check, read the task's stopped reason and the startup log line (read-only).
- Expected: 503 from both calls. The startup error names `services.api-key-secret-id`.
- Cost risk: a short-lived staging task.
- Cleanup: `/rollback` to the previous revision.

### B6. S3 Vectors transient failure on the request path (requirement 17)

- Proves: when the vector store fails, the answer still carries the deterministic claims and a `SEMANTIC_UNAVAILABLE` note, never a 5xx. Induced only by configuration, never by throttling the real service.
- Prerequisites: a staging revision whose `SCHOLARCHAIN_S3_VECTORS_INDEX_RESEARCHER_PROFILE` names an index that does not exist. This is a configuration change through deploy-engineer.
- Command: one authenticated metric question, with the response saved to `<EVIDENCE_DIR>/b6.json`.
- Expected: 200, `status` ANSWERED with a VERIFIED metric claim, and a limitation or missing note naming semantic context. No AWS error text in the body.
- Cost risk: one workflow run (a few cents of model calls).
- Cleanup: `/rollback`.

---

## Recording results

- For each step: the exact command (with placeholders, never real values), exit code or HTTP status, the evidence file path, and PASS, FAIL or SKIP. Label everything REAL-AWS.
- A FAIL is routed to its owner through the orchestrator: storage-engineer (adapters), rag-engineer (retrieval and verification), service-engineer (routes and logging), infra-engineer (IAM and resources).
