# Phase 8 runbook: embedding and S3 Vectors ingestion (human-run)

Owner: documentation-engineer. Sources: the rag-engineer runbook text for Phase 8, and
[STORAGE-DESIGN.md section 16](../../modules/storage/STORAGE-DESIGN.md) (section 12 for the
export sync). I checked every main class, flag, default, and exit code below against the code:

- [`ProfileSourceMain.scala`](../../modules/storage/src/main/scala/scholarchain/storage/loader/ProfileSourceMain.scala)
- [`SemanticIngestMain.scala`](../../modules/rag/src/main/scala/scholarchain/rag/ingest/SemanticIngestMain.scala)
- [`SemanticSmokeMain.scala`](../../modules/rag/src/main/scala/scholarchain/rag/smoke/SemanticSmokeMain.scala)

None of these commands has been run. This runbook contains **no measured results**. Every
expected count is cited to its source, and every cost figure is an estimate.

A human runs every step in this runbook. No agent runs it, and nothing in `sbt check` runs it.

---

## Read this first

> **1. The Voyage key lives in the shell only.**
> Read it with `read -s` so it is never echoed, never written to a file, and never typed on a
> command line that shell history records:
>
> ```
> read -s VOYAGE_API_KEY && export VOYAGE_API_KEY
> ```
>
> Never put it in a config file, an `.env` file, a script, or an `export VOYAGE_API_KEY=...`
> line. When you are done (or you stop), run `unset VOYAGE_API_KEY`.
>
> **Secrets exception (human-approved, narrow scope).** Reading `VOYAGE_API_KEY` from the
> environment is allowed **only** for this local batch ingestion and smoke, run by a human. It
> does not apply to anything deployed. Deployed services must take the key from AWS Secrets
> Manager (`rag.embedding.api-key-secret-id`, see
> [`reference.conf`](../../modules/core/src/main/resources/reference.conf)), as CLAUDE.md
> requires.

> **2. Credentials differ by step.**
>
> | Step | Main | `AWS_PROFILE` allowed? |
> | --- | --- | --- |
> | 1 | storage `ProfileSourceMain` | Yes. storage ships the AWS SDK STS module. |
> | 4, 5, 6 | rag `SemanticIngestMain` (live), rag `SemanticSmokeMain` | **No.** These steps refuse `AWS_PROFILE` and web identity (`AWS_WEB_IDENTITY_TOKEN_FILE` / `AWS_ROLE_ARN`) with **exit 6**. |
> | 3 | rag `SemanticIngestMain` dry run | Not used. The dry run builds no AWS client. |
>
> For steps 4 to 6, export the credentials as environment variables and unset the profile:
>
> ```
> eval "$(aws configure export-credentials --profile <loader profile> --format env)"
> unset AWS_PROFILE
> ```
>
> You can instead run where an attached instance or task role supplies the credentials. If the
> session expires, re-export the credentials. Source: `LiveBackends.CredentialsMessage` and
> `credentialsRefused` in
> [`Backends.scala`](../../modules/rag/src/main/scala/scholarchain/rag/ingest/Backends.scala).

> **3. The target is 10,000 vectors. If the step 3 dry run exits 3, STOP.**
> `SemanticIngest.MinimumMeaningfulUnits = 10000`
> ([`SemanticIngest.scala`](../../modules/rag/src/main/scala/scholarchain/rag/ingest/SemanticIngest.scala)).
> Exit 3 is `SHORTFALL`: fewer meaningful units were rendered than the minimum, and nothing was
> enqueued or embedded. There is **no instructor approval** for running below the minimum, so
> **never pass `--allow-below-minimum-units true`**. Report the shortfall and its per-index
> numbers instead.

> **4. `paper-abstract-v1` holds generated paper summaries, not licensed abstracts.**
> The index name is historical. Every document in it is rendered by the generated
> paper-summary template (token `paper-summary.t<N>`; the version number changes between
> releases), whose text starts with `Representative paper`. The ingest report says so in
> `abstractTextPolicy` (`"disabled: paper-abstract index holds generated paper summaries"`), and
> the renderer version ends in `abstracts-disabled`. Do not describe these vectors as abstracts
> in any report.

> **5. Never delete vectors or objects.**
> No step deletes, overwrites, or "cleans up" S3 objects, S3 Vectors indexes or vectors,
> DynamoDB items, or local raw results. Cleanup is a separate task that only a human performs,
> outside this runbook (CLAUDE.md, escalation rules in `docs/agents.md` section 4).

> **6. Budget: $25 in total.** The budget covers AWS charges before credits, plus Voyage, plus
> Anthropic. Record the spend in [Cost tracking](#cost-tracking-against-the-25-budget) before and
> after the live steps, and stop if you are approaching the budget.

> **7. Limitation: Bedrock is not used.** Embeddings use Voyage (`voyage-4-lite`), and answer
> synthesis uses the Anthropic API, both with instructor approval. The provider, model, and
> dimension are config-driven (`rag.embedding.provider`, `rag.embedding.model-id`, and
> `rag.embedding.dimension` in
> [`reference.conf`](../../modules/core/src/main/resources/reference.conf)), so a Bedrock adapter
> can be added later. None is built now.

---

## 0. Prerequisites

1. **Configuration.** Export `SCHOLARCHAIN_CONFIG_FILE=<versioned config>`. The file must set
   `scholarchain.aws.account-id`, `scholarchain.aws.region`, `scholarchain.storage.s3.bucket`,
   every `scholarchain.storage.dynamodb.tables.*` name, and
   `scholarchain.storage.s3-vectors.bucket`. Any key left at `CHANGE_ME` (see
   [`reference.conf`](../../modules/core/src/main/resources/reference.conf)) makes storage's
   runtime factory refuse the run and list every bad key (STORAGE-DESIGN 16.3). In rag this
   shows as exit 2 with `storage configuration: ...`.
   The five index names default to `researcher-profile-v1`, `collaboration-community-v1`,
   `paper-abstract-v1`, `collaboration-path-v1`, and `topic-institution-summary-v1`.
2. **Voyage key.** Load it with `read -s` as shown in "Read this first", item 1. You need it only
   for steps 4 to 6.
3. **Local Round 4 export.** Make a local sync of the Round 4 export into `./phase6-round4`,
   using the sync list in
   [STORAGE-DESIGN.md section 12](../../modules/storage/STORAGE-DESIGN.md). That list covers all
   twelve tables that `ProfileSourceExtract.Tables` reads.
4. **Phase 7 subset.** You need the `NeptunePrepMain --out` directory from Phase 7. The subset
   is read from the `:ID` column of its `nodes/researcher.csv` and `nodes/work.csv`.
5. **Export manifest.** It must exist at
   `modules/spark/target/phase-06/stage-b/a01/round-4/export/export-manifest.json`. That path is
   build output and is not tracked by git, so `sbt clean` removes it. Check that it is present
   before you start.
6. **Commit.** Set `<commit>` to the output of `git rev-parse HEAD`, taken on a clean, committed
   tree (`git status` shows nothing). Only `SemanticIngestMain` (steps 3 to 5) checks the format of
   `--git-commit`. `SemanticSmokeMain` has no `--git-commit` flag, and `ProfileSourceMain` takes
   the flag without checking its format. `SemanticIngestMain` requires exactly 40 lowercase hex
   characters, and rejects anything else with exit 2.
7. **Report directory.** Run `mkdir -p ./rag-reports` before step 3. Both rag mains check
   `--report-out` before they do any work
   ([`ReportOut.scala`](../../modules/rag/src/main/scala/scholarchain/rag/ingest/ReportOut.scala)):
   - If the file already exists, or its parent directory does not exist, the main exits 2 and
     does nothing.
   - If the final create-new write fails, the main exits 1, even if the run itself succeeded. The
     JSON is then on stdout only.

   **Use a new file name for every invocation**, including every resume and re-run.

---

## 1. Profile-source extraction, subset mode (storage)

Credentials: `AWS_PROFILE` is allowed.

**Dry run** (parses the arguments, reads the slice and the manifest, and builds no AWS client):

```
SCHOLARCHAIN_CONFIG_FILE=<config> AWS_PROFILE=<loader profile> sbt "storage/runMain scholarchain.storage.loader.ProfileSourceMain --export-root ./phase6-round4 --export-manifest modules/spark/target/phase-06/stage-b/a01/round-4/export/export-manifest.json --actual-export-uri s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export --dataset-id <dataset ids joined with +> --git-commit <commit> --mode subset --subset-dir <NeptunePrepMain --out dir> --subset-label neptune-subset --dry-run true"
```

The dry run prints `slice ProfileSourceSlice(...)`, which includes the researcher and work
counts, followed by `; export run <id>` and `dry run: no AWS client built`. The Phase 7 Neptune
subset had 1,417 researchers and 11,803 works (source:
[`docs/agent-runs/phase-07/neptune-burst-evidence.md`](../agent-runs/phase-07/neptune-burst-evidence.md),
line 9). If the dry run prints other counts, stop and find out why before you continue.

> `ProfileSourceMain` parses strictly (`parseArgs` and `KnownFlags` in the source).
>
> - `--dry-run` accepts only `true` or `false`. Any other value exits 2.
> - Leaving `--dry-run` out means a dry run. Only an explicit `--dry-run false` writes.
> - Unknown flags, repeated flags, and tokens that are not flags in a flag position all exit 2.
>
> The accepted flags are `--export-root`, `--export-manifest`, `--actual-export-uri`,
> `--dataset-id`, `--git-commit`, `--mode`, `--subset-dir`, `--subset-label`,
> `--max-records-per-shard`, `--top-k`, `--max-authors`, `--windows`, and `--dry-run`.

**Live run.** Run the same command with `--dry-run true` replaced by `--dry-run false`:

```
SCHOLARCHAIN_CONFIG_FILE=<config> AWS_PROFILE=<loader profile> sbt "storage/runMain scholarchain.storage.loader.ProfileSourceMain --export-root ./phase6-round4 --export-manifest modules/spark/target/phase-06/stage-b/a01/round-4/export/export-manifest.json --actual-export-uri s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export --dataset-id <dataset ids joined with +> --git-commit <commit> --mode subset --subset-dir <NeptunePrepMain --out dir> --subset-label neptune-subset --dry-run false"
```

It prints:

- `manifest: s3://<runtime-bucket>/semantic-context/profile-source/run-<hex>/source-manifest.json`.
  Record this URI, because steps 2 to 5 use it.
- `records: <type>=<n>, ...`
- `rejected: <n>; already extracted: <true|false>`. Rejected rows go to
  `s3://<runtime-bucket>/reports/storage-profile-source/run-<hex>/rejected-records.jsonl`.
- `ledger: <status> <run id>`

Optional flags and their defaults: `--max-records-per-shard 5000`, `--top-k 10`,
`--max-authors 25`, and `--windows 1000-2027,2011-2015,2016-2020,2021-2025`. Do not use
`--mode full`. Its memory needs have not been sized, and it is an expensive-scale change that
needs a human decision (STORAGE-DESIGN 16.1 and 16.5).

| Exit | Meaning (ProfileSourceMain) |
| --- | --- |
| 0 | Done, or the dry run finished |
| 1 | The export manifest is unreadable, the STS check failed, the configuration is invalid, or the extraction failed at runtime |
| 2 | Bad arguments, or the slice cannot be built. Bad arguments include an odd argument count, a token that is not a flag, an unknown or repeated flag, a `--dry-run` value other than `true` or `false`, a missing required flag, and `--mode subset` without `--subset-dir`. |

## 2. Local mirror of the profile-source run

Copy the run to a local mirror for the dry run:

```
aws s3 sync s3://<runtime-bucket>/semantic-context/profile-source/run-<hex>/ ./rag-mirror/semantic-context/profile-source/run-<hex>/
```

This only reads from S3. The dry run maps each file under `./rag-mirror` to the object whose
key is its path relative to `./rag-mirror` (`DryRunBackends.mirror`), so keep the
`semantic-context/profile-source/run-<hex>/` structure exactly.

## 3. SemanticIngestMain dry run (no Voyage, no AWS)

```
SCHOLARCHAIN_CONFIG_FILE=<config> sbt -J-Xmx6g "rag/runMain scholarchain.rag.ingest.SemanticIngestMain --profile-source-manifest s3://<runtime-bucket>/semantic-context/profile-source/run-<hex>/source-manifest.json --git-commit <commit> --types all --shard-size 200 --dry-run true --local-root ./rag-mirror --report-out ./rag-reports/ingest-dry-run.json"
```

- `--dry-run` defaults to `true`, and `--dry-run true` requires `--local-root`. The dry run
  embeds with a deterministic offline embedder (`provider = dry-run-deterministic`) that uses the
  live model version and batch limits, and writes into an in-memory vector store.
- The bucket in `--profile-source-manifest` must equal the configured runtime bucket. If it does
  not, the run exits 2 with `the manifest is not in the configured runtime bucket`.
- If memory is tight, add `--dry-run-embed false`. The run then stops after the in-memory queue
  is written.

Review the report:

- `units.totalUnits`, `units.minimumUnits` (10000), and `units.belowMinimumAllowed` (must be
  `false`).
- For each entry in `units.perIndex`: `sourceRecords`, `refused`, `notMeaningful`, and `units`.
- `units.refusalSamples`: the entity, the window, and up to 5 reasons each.
- `rendererVersion`, `embeddingModelVersion`, `queue.duplicatesCollapsed`, `queue.rejected`.

| Exit | Meaning (SemanticIngestMain) | Action |
| --- | --- | --- |
| 0 | Done: `units.totalUnits >= 10000` | Continue, unless any index has a large refused share |
| 1 | Runtime failure (`<stage> failed: ...`), or the run finished but its `--report-out` file could not be written (`report NOT written to ...`, JSON on stdout only) | STOP. For a report-write failure, save stdout, then investigate. |
| 2 | Bad arguments or configuration, or `--report-out` names an existing file or a directory that does not exist (checked before any work) | Fix and re-run with a new report file name |
| 3 | `SHORTFALL`: fewer meaningful units than the minimum. Nothing was enqueued or embedded. A report-write failure does not change this code. | **STOP.** Never use `--allow-below-minimum-units`. |
| 5 | The ingest ran but did not complete: pending shards, dead-lettered shards, or a fatal or stopped run. The ledger records any incomplete invocation as `failed`. | Apply the expected-path rule in step 4: a clean pause continues, anything else STOPs |
| 6 | Credentials refused (`AWS_PROFILE` or web identity) | Export the credentials, unset `AWS_PROFILE`, and re-run |

Exit code 4 is no longer used.

## 4. Live smoke: one shard

1. Load the Voyage key with `read -s`.
2. Export the credentials and unset the profile ("Read this first", item 2).
3. Run the step 3 command with `--dry-run false --max-shards-per-invocation 1`, a new
   `--report-out`, and **without** `--local-root`. Passing `--local-root` on a live run exits 2
   with `--local-root is only for --dry-run true`.

```
SCHOLARCHAIN_CONFIG_FILE=<config> sbt -J-Xmx6g "rag/runMain scholarchain.rag.ingest.SemanticIngestMain --profile-source-manifest s3://<runtime-bucket>/semantic-context/profile-source/run-<hex>/source-manifest.json --git-commit <commit> --types all --shard-size 200 --dry-run false --max-shards-per-invocation 1 --report-out ./rag-reports/ingest-smoke.json"
```

Expected outcome (from the code paths, not a measured result):

- The run exits 5, and the paused-run message appears. Its shape comes from
  `VectorIngestionDriver.scala` (the ledger `fail` reason) and `SemanticIngestMain.scala` (the
  `ingest incomplete:` prefix). On stderr it reads:

  ```
  SemanticIngestMain: ingest incomplete: ingest not complete: done 1/<N> shards, dead-lettered 0, pending <K>; this invocation: written <w>, skippedUnchanged <s>, rejected 0, failedAttempts <f>, retries <r>; status <snapshot URI>
  ```

  The same reason appears in the report as `ingest.failure`.
- **The ledger shows `failed` for a paused run, and this is expected.** The driver records an
  incomplete invocation as a `failed` ledger entry with the reason above. That is why
  `ingest.ledgerStatus` is `"failed"` and `ingest.complete` is `false`. A `failed` entry is the
  state the next `begin` restarts from, so step 5 resumes it.
- `shards.done` is 1, `shards.deadLettered` is 0, and `shards.pending` is `N - 1`.
- `ingest.written + ingest.skippedUnchanged` is at most 200, which is the shard size.
- `ingest.rejected` is `0`, and `ingest.deadLetters` is `0`.
- `embeddingModelVersion` is `voyage:voyage-4-lite:1024`.

**Rule for the expected path.** Treat exit 5 as a successful pause only when **all** of these
hold:

- (a) the text after `ingest incomplete: ` starts with `ingest not complete:`, with **no**
  `stopped:` prefix;
- (b) it contains `dead-lettered 0`;
- (c) it contains `pending <K>` with K at least 1;
- (d) it contains `rejected 0`.

If the queue has only one shard, the run completes instead and exits 0 with
`ingest.ledgerStatus = "succeeded"`. That outcome is also fine.

Other outcomes:

- **Exit 5 that fails the rule above** is a STOP condition. That means a `stopped: ...` prefix,
  `dead-lettered` above 0, `rejected` above 0, or `done 0/<N>`. This covers:
  - a fatal embedding error (HTTP 401 or 403, a missing key, or an unknown model);
  - access denied;
  - a request-level Voyage HTTP 400.

  For an HTTP 400, the embedder sends one fixed canary text. If the canary is refused too, the
  error is `Fatal`: the run stops and nothing is dead-lettered. The message contains `HTTP 400
  for the batch of <n> text(s) and for the fixed canary text: a request-level refusal`. Only if
  the canary is accepted is the batch bisected to find the bad inputs, which are then rejected
  (`VoyageTextEmbedder.scala`).
- **Exit 1 with `report NOT written to ...`:** the run's JSON is on stdout only. Save it.
- **Exit 6:** the credentials came from a profile or web identity. Export them and re-run.
- **Exit 2 with `storage configuration: ...`:** fix the listed configuration keys.
- **Exit 2 with `VOYAGE_API_KEY is not set in this shell`:** load the key with `read -s`.

## 5. Full bounded run and resume

Re-run the step 4 command **without** `--max-shards-per-invocation`, with
`--report-out ./rag-reports/ingest-full.json`. If you invoke it more than once, use a new name
each time, for example `ingest-full-2.json`.

- The same arguments produce the same run IDs. Shards that are already done are not touched, and
  unchanged documents are skipped before embedding (`skippedUnchanged`).
- Expected: exit 0, `ingest.complete = true`, and `ingest.ledgerStatus = "succeeded"`.
- The bounded profile (STORAGE-DESIGN 16.5, defaults in `IngestOptions`): `writeRatePerSecond`
  5, `writeBatchSize` 100, `embedBatchSize` 64, `maxAttemptsPerShard` 3. Aborted attempts have
  their own bound, `maxAbortedAttemptsPerShard`, default 10 (STORAGE-DESIGN 16.4). The CLI cannot
  change any of these values. Anything larger is an expensive-scale change that needs a human
  decision.
- Provenance includes `reports/<stage>/run-<hex>/_config.json`. The `embedding-render` (queue)
  run's copy holds the literal `embedding.renderer-version`.

**Resume.** Re-run the identical command, apart from a new `--report-out`. The command is
idempotent.

- **A crashed invocation leaves a `started` ledger entry, and a re-run inside the lease is
  refused.** The run does not wait. `RunLedgerStore.begin` is a conditional put
  (`Stores.scala`). It accepts a re-run only when there is no entry yet, when the entry is
  `failed`, or when a `started` entry is older than the lease (`DefaultLeaseMillis`, 6 hours).
  Inside the lease, the run exits 1 with a message of this shape, assembled from
  `SemanticIngest.scala`, `DynamoKvTable.scala`, and `ConditionSemantics.scala`:

  ```
  SemanticIngestMain: ingest failed: Conflict(<run-ledger table>,<key>,status is started, not one of failed; a started entry is taken over only when startedKey < <cutoff> (lease expired), stored <startedKey>)
  ```

  First make sure no other invocation is still running. Then **wait until 6 hours after the
  crashed run's start** (the stored `startedKey`), and re-run the identical command with a new
  `--report-out`. Never edit or delete the ledger item to skip the wait.
- If shards are dead-lettered, fix the cause and re-run with `--retry-generation 1` (or the next
  number). That starts a new budget, and unchanged documents are still skipped without an
  embedding call.
- **Aborted-attempt bound.** Fatal errors abort an attempt without using the retry budget, so
  aborted attempts are counted separately. When a shard reaches `maxAbortedAttemptsPerShard`
  (default 10), the invocation claims nothing more. It exits 5, and the failure text contains:
  `shard <id> has <n> aborted attempts (limit 10); fix the fatal cause, then start a new run
  with a higher retryGeneration`.
  **Do not simply re-run the same command.** Fix the fatal cause first, such as the key, the
  model, access, or a request-level HTTP 400. Then re-run with the next `--retry-generation`.
- If the credentials have expired, re-export them.

**Duplicate-handling evidence.** After exit 0, run the identical command once more, with a new
`--report-out` such as `./rag-reports/ingest-rerun.json`. Record `ingest.skippedUnchanged`,
`ingest.written`, `ingest.alreadySucceeded`, and `queue.duplicatesCollapsed` from both reports.

## 6. SemanticSmokeMain: retrieval smoke and latency

**Resolve the anchors.** For each anchor prefix in
[`live-smoke-queries.conf`](../../modules/rag/src/main/resources/scholarchain/rag/smoke/live-smoke-queries.conf)
(`res:bd69d46a`, `res:f9e5fa3f`, `res:c50320b2`, `res:d12c6cb9`), run this read-only query in
Neptune:

```
MATCH (r:Researcher) WHERE r.id STARTS WITH '<prefix>' RETURN r.id
```

Each query must return exactly one row. Also confirm that each anchor appears in the subset's
`nodes/researcher.csv` (`confirm-in-subset = true` in the spec).

**Run the smoke.** Load the Voyage key with `read -s`, and export the credentials. Then run:

```
SCHOLARCHAIN_CONFIG_FILE=<config> sbt "rag/runMain scholarchain.rag.smoke.SemanticSmokeMain --resolve res:bd69d46a=<full>,res:f9e5fa3f=<full>,res:c50320b2=<full>,res:d12c6cb9=<full> --latency-samples 20 --report-out ./rag-reports/smoke.json"
```

- `--resolve` takes `prefix=fullId` pairs, and each full ID must start with its prefix. If it does
  not, the run exits 2.
- `--latency-samples` must be between 1 and 200 (default 20).
- An anchor prefix you leave out of `--resolve` is **skipped, not failed**. Exit 0 therefore does
  not prove that every query ran. Check `passed`, `failed`, `skipped`, and each query's `reason`.

| Exit | Meaning (SemanticSmokeMain) |
| --- | --- |
| 0 | Every query passed or was skipped, and the report file was written |
| 1 | At least one query failed, storage failed, or the `--report-out` file could not be written (JSON on stdout only) |
| 2 | Bad arguments, configuration, or smoke spec; `VOYAGE_API_KEY` is not set; or `--report-out` names an existing file or a directory that does not exist (checked before any work) |
| 6 | Credentials refused (`AWS_PROFILE` or web identity) |

The report contains:

- `queries[]`, each with `rank`, `maxRank`, `status`, `reason`, and `topEntities`.
- `latency[]`, one entry per index, each with `p50Millis`, `p95Millis`, `maxMillis`, `queries`,
  `succeeded`, and `errors`.
- `indexCounts[]` for all five indexes, from storage's bounded, read-only `countVectors`. Each
  entry has `counted`, `pages`, `complete`, `lowerBoundOnly`, and `error`.
- `indexCountsComplete`.

If `indexCountsComplete` is true, compare each count with step 5's
`ingest.perIndex[].written + skippedUnchanged`. Add these across all invocations of the run.
`lowerBoundOnly: true` means the count stopped at the page bound, so it is a lower bound, not a
total.

## 7. Read-only cross-check with the AWS CLI

Run these for each of the five indexes. They were **not** replayed. They are AWS CLI commands
and not repository code, so check the syntax with `aws s3vectors list-vectors help` before you
rely on them. Also confirm that `--query 'length(vectors)'` counts across all pages. If you are
unsure, use the smoke's `indexCounts` as the count of record.

```
aws s3vectors list-vectors --vector-bucket-name <vb> --index-name <index> --query 'length(vectors)' --output json
aws s3vectors list-vectors --vector-bucket-name <vb> --index-name <index> --max-items 1
aws s3vectors get-vectors --vector-bucket-name <vb> --index-name <index> --keys <key> --return-metadata
aws s3 cp <textUri> -
```

Check each of these:

- The metadata has `embeddingModelVersion = voyage:voyage-4-lite:1024`.
- `textUri` and `textSha256` are present.
- For `paper-abstract-v1`, the text starts with `Representative paper`. A `Citations` line is
  emitted only when `citationCount` is set, and it is always `null` for this export
  (STORAGE-DESIGN 16.1), so no `Citations` line should appear. There is no `Abstract` line.

---

## Where outputs land

| Output | Location (runtime bucket unless noted) |
| --- | --- |
| Profile source | `semantic-context/profile-source/run-<hex>/` (`<type>/part-NNNNN.jsonl`, `source-manifest.json`) |
| Profile-source rejections | `reports/storage-profile-source/run-<hex>/rejected-records.jsonl` |
| Vector texts | `semantic-context/vector-text/<documentType>/<2 hex>/<sha256>.txt` (content-addressed, shared by runs) |
| Embedding queue | `semantic-context/embedding-queue/run-<queue hex>/` (`queue-manifest.json`, shards, `attempts/...`) |
| Queue rejections | `reports/embedding-render/run-<queue hex>/rejected-records.jsonl` |
| Ingest snapshots | `reports/storage-vector-ingest/run-<ingest hex>/invocations/invocation-NNNN.json`, with `dead-letter/` alongside |
| Provenance | `_provenance.json`, `_manifest.json`, and `_config.json` under each run's `reports/<stage>/run-<hex>/` |
| Ledger | RunLedger and ArtifactRegistry entries in DynamoDB |
| rag reports | stdout, and the create-new local files `./rag-reports/*.json` |

## Voyage cost estimate (UNVERIFIED)

This is rag-engineer's estimate. Nothing below has been measured, and the Voyage price is
**unverified**. Check the current Voyage pricing for `voyage-4-lite` before you run.

| Assumption | Value | Status |
| --- | --- | --- |
| Units, at most | about 22,500 = researcher-windows 5,668 + works 11,803 + communities 2,834 + paths about 500 + topics and institutions about 1,700 | 11,803 works matches the Phase 7 subset evidence. 5,668 and 2,834 come from rag-engineer and are not found in repository evidence. 500 and 1,700 are assumptions. |
| Tokens per unit | about 333 | Assumption |
| Total tokens | about 7.5M | Derived (22,505 x 333 = about 7.49M) |
| Price | $0.02 per 1M tokens | **Assumed, unverified** |
| Cost | about $0.15, or about $0.30 worst case | Derived from the assumptions above |

Step 3 gives the real `units.totalUnits`. Rework the estimate from that number before step 5.

## Stop conditions

Stop and report through the orchestrator if any of these happens:

- Step 3 exits 3, or any index has a large refused share in `units.perIndex`.
- Any rag step exits 1, 2, or 6, and the cause is not a simple fix to an argument or the
  credentials.
- Step 4 or 5 exits 5 and the message **fails** the expected-path rule in step 4. In other words,
  the message after `ingest incomplete: ` has a `stopped: ...` prefix, or shows
  `dead-lettered` above 0, `rejected` above 0, or `done 0/<N>`. This covers:
  - a fatal embedding error: HTTP 401 or 403, a missing key, an unknown model, or a
    request-level HTTP 400 confirmed by the canary;
  - access denied;
  - `fix the fatal cause, then start a new run with a higher retryGeneration`, meaning a shard
    reached `maxAbortedAttemptsPerShard` (default 10).

  An exit 5 that matches the rule (`ingest not complete: ...`, `dead-lettered 0`,
  `pending <K>` with K at least 1, `rejected 0`, and ledger `failed`) is the expected pause. It
  is **not** a stop condition.
- The smoke shows `rejected > 0` or any dead letters.
- `embeddingModelVersion` is not `voyage:voyage-4-lite:1024`.
- Self-retrieval fails for an anchor that is confirmed to be in the subset.
- A complete index count is lower than the written totals.
- `ingest.replaced` or `ingest.metadataUpdated` (overall, or `ingest.perIndex[].replaced` /
  `ingest.perIndex[].metadataUpdated`) is non-zero on the first full run or on the re-run (E3).
  Stop and investigate. `replaced` also counts a model-version change or malformed stored
  metadata, not only a text change. The reports record the replaced and metadata-updated keys
  only as counts (`VectorIngestionDriver.scala` keeps only the size of each key list), so tracing
  them means re-querying the vectors.
- The E6c check fails: the fetched text's SHA-256, with `sha256:` put in front of the hex, does
  not equal the stored `textSha256`.
- The cost or throughput is far above the estimate, or the running total in
  [Cost tracking](#cost-tracking-against-the-25-budget) approaches $25.
- Never delete vectors or objects. Cleanup is human-only.

Finally, run `unset VOYAGE_API_KEY`, and clear the exported `AWS_*` variables.

---

## Cost tracking against the $25 budget

The $25 budget covers everything in this phase: AWS charges **before credits**, plus Voyage, plus
Anthropic. The human fills this table from the provider consoles, once before step 4 and once
after step 7. Every cell is "not yet measured" until the human fills it from a console reading.
Do not copy the estimates above into this table.

This table is evidence item **E13**. Evidence item **E14** (S3 object counts and sizes for
`semantic-context/vector-text/` and the profile-source and embedding-queue run prefixes) supplies
the object and storage-size input for the S3 part of the AWS line.

| Line | Source of the figure | Before step 4 | After step 7 | Phase 8 delta |
| --- | --- | --- | --- | --- |
| AWS (before credits) | AWS Cost Explorer, filtered to this account. Show unblended cost **before** credits (exclude credits with the charge-type filter; check the console's current filter names), daily granularity, grouped by service, covering S3, S3 Vectors, DynamoDB, and Neptune if running. Cost Explorer data lags by up to about a day, so re-check the next day and note the time of each reading. | not yet measured | not yet measured | not yet measured |
| Voyage | The Voyage dashboard: token usage for `voyage-4-lite` over the run window, multiplied by the price on the Voyage pricing page on the day of the run (record the price and the date). Compare the token usage with the `ingest.embedCalls` and units in the reports. | not yet measured | not yet measured | not yet measured |
| Anthropic | Synthesis is not run in this phase. Expected $0. Record the console reading anyway. | not yet measured | not yet measured | not yet measured |
| **Total** | Sum of the three lines above | not yet measured | not yet measured | not yet measured |
| **Budget remaining** | $25 minus the Total | not yet measured | not yet measured | N/A |

---

## Evidence checklist for the Phase 8 report

Capture every item from the actual report files. Do not round or paraphrase the numbers. Record
the exit code of every invocation.

**Label every evidence item** in the Phase 8 report as one of these:

- **REAL-AWS**: produced by a live run against the real AWS account, and Voyage where it applies.
  This covers steps 1 (`--dry-run false`), 4, 5, 6, and 7, and the console figures.
- **LOCAL/FIXTURE**: produced locally with no AWS or Voyage call. This covers the step 1 dry run,
  the step 3 dry run (deterministic offline embedder, in-memory stores), facts read from
  repository source, and any unit-test or fixture output.

Never present a LOCAL/FIXTURE number as a measurement of the deployed system. If one item draws
on both kinds of source, split it into separately labelled lines.

| # | Evidence | Where to read it | Label |
| --- | --- | --- | --- |
| E1 | Throughput | `ingest-full*.json`: `ingest.throughput.elapsedSeconds`, `documentsPerSecond`, `vectorsPerSecond`, and `ingest.embedCalls` | REAL-AWS |
| E2a | Rejected records: profile source | Step 1 live stdout `rejected: <n>`, and `reports/storage-profile-source/run-<hex>/rejected-records.jsonl` | REAL-AWS |
| E2b | Rejected records: render and enqueue (queue provenance, STORAGE-DESIGN 16.4) | The `embedding-render` run's `_provenance.json`. Record the input, output, and rejected record counts, and the counters `source-records.input`, `source-records.rendered`, `source-records.rejected-upstream`, `source-records.not-meaningful`, every `source-records.not-meaningful.<type>`, `documents.input`, `documents.queued`, `documents.rejected-at-enqueue`, `documents.duplicates-collapsed`, every `rejected.*`. Count the lines of `reports/embedding-render/run-<queue hex>/rejected-records.jsonl` by `stage` (`render` or `enqueue`). Check the identity `source-records.input = rendered + rejected-upstream + not-meaningful`. | REAL-AWS (live run's queue). The step 3 dry-run queue is LOCAL/FIXTURE. |
| E2c | Rejected records: report fields | `queue.rejected` and `queue.rejectedUri`; `ingest.rejected` and `ingest.perIndex[].rejected`; `units.perIndex[].refused` and `notMeaningful`; `units.refusalSamples` | REAL-AWS from `ingest-full*.json`; LOCAL/FIXTURE from `ingest-dry-run.json` |
| E3 | Duplicate handling | `queue.duplicatesCollapsed` and `ingest.duplicatesCollapsed`. On the re-run (`ingest-rerun.json`): `ingest.skippedUnchanged`, `ingest.written`, `ingest.alreadySucceeded`. On the first full run **and** on the re-run, record `ingest.replaced` and `ingest.metadataUpdated` (with the per-index `ingest.perIndex[].replaced` and `ingest.perIndex[].metadataUpdated`); the expected value of both is 0 on each. **A non-zero value is a STOP-and-investigate**: it means a vector key already held different content. `replaced` means the text (`textSha256`) or the embedding model version differed, or the stored metadata was malformed. `metadataUpdated` means the text and model were the same but other metadata changed (`VectorBatchWriter.scala`; JSON fields in `SemanticIngest.scala`). | REAL-AWS |
| E4 | Query latency | `smoke.json`: `latency[]` `p50Millis`, `p95Millis`, `maxMillis`, `queries`, and `errors` for each index | REAL-AWS |
| E5 | Index counts | `smoke.json`: `indexCounts[]` (`counted`, `complete`, `lowerBoundOnly`) and `indexCountsComplete`, compared with `ingest.perIndex[].written + skippedUnchanged`. Add the step 7 CLI counts if run. | REAL-AWS |
| E6a | Metadata schema (declared) | `VectorMetadata` fields ([`StoreRecords.scala`](../../modules/core/src/main/scala/scholarchain/core/model/StoreRecords.scala)): `schemaVersion`, `documentType`, `entityId`, `chunkOrdinal`, `researcherId`, `windowStart`, `windowEnd`, `sourceDataset`, `topicIds`, `institutionIds`, `communityId`, `embeddingModelVersion`, `textSha256`, `runId`, `textUri` | LOCAL/FIXTURE (repository source) |
| E6b | Metadata schema (stored) | One sampled `get-vectors --return-metadata` output from step 7 | REAL-AWS |
| E6c | Stored text integrity (step 7 text fetch) | Record the `textUri` and `textSha256` from the E6b `get-vectors --return-metadata` sample. Fetch and hash the text with `aws s3 cp <textUri> - \| shasum -a 256`. `shasum` prints `<64 hex>  -`. The stored `textSha256` has the form `sha256:<64 lowercase hex>` (`StableHash.textSha256`, enforced by `VectorMetadata`; `Sha256.scala`). To compare, put `sha256:` in front of the `shasum` hex, for example `printf 'sha256:%s\n' "$(aws s3 cp <textUri> - \| shasum -a 256 \| cut -d' ' -f1)"`, and check that the result equals `textSha256` exactly. The object key also ends in `<same 64 hex>.txt` (`S3Layout.documentTextKey`). Record the URI, both hash strings, and whether they match. A mismatch is a STOP condition. | REAL-AWS |
| E7 | Embedding model version | `embeddingModelVersion` in each report. The expected value is `voyage:voyage-4-lite:1024`. | REAL-AWS for live reports. The dry run reports the same string with `embeddingProvider = dry-run-deterministic`, which is LOCAL/FIXTURE. |
| E8 | Renderer version | `rendererVersion` exactly as printed in the ingest report. Its form is `rag-render.v<N>+<template tokens>+<chunker version>+abstracts-disabled` (`RendererVersion.of`). Do not assume a particular version number. Also record the literal `embedding.renderer-version` from the queue run's `_config.json`. | REAL-AWS (live run); LOCAL/FIXTURE (dry run) |
| E9 | Report files | Local paths of `ingest-dry-run.json`, `ingest-smoke.json`, every `ingest-full*.json`, `ingest-rerun.json`, and `smoke.json` | Label each file: `ingest-dry-run.json` is LOCAL/FIXTURE, the rest are REAL-AWS |
| E10 | Provenance | S3 URIs of `_provenance.json` (and `_config.json`) for `storage-profile-source`, `embedding-render`, and `storage-vector-ingest` runs; the `source-manifest.json` URI; the `queue.manifestUri`; `ingest.snapshotUri`; any `ingest.deadLetterUris` | REAL-AWS |
| E11 | Run identity | `<commit>`, `profileSource.runId`, `profileSource.manifestSha256`, `queue.queueRunId`, `ingest.ingestRunId`, `ingest.ledgerStatus` for each invocation. The expected values are `failed` for the paused one-shard smoke and any paused or resumed invocation, and `succeeded` for the completing run. Record each with its `ingest.failure` text. | REAL-AWS |
| E12 | Smoke outcome | `passed`, `failed`, `skipped`, and for each query `rank`, `status`, and `reason`, plus the `--resolve` mapping you used | REAL-AWS |
| E13 | Cost | The [Cost tracking](#cost-tracking-against-the-25-budget) table: AWS before credits, Voyage, Anthropic, and the total against $25 | REAL-AWS (console readings) |
| E14 | S3 object counts and sizes | Run `aws s3 ls s3://<runtime-bucket>/<prefix> --recursive --summarize` once for each prefix below, and record the `Total Objects` and `Total Size` lines (bytes) and the time of each listing. The prefixes come from "Where outputs land" and `S3Layout`, assuming the default `semantic-context` prefix (`scholarchain.storage.s3.prefixes.semantic-context` in `reference.conf`; use the configured value if it differs). (1) `semantic-context/vector-text/`: content-addressed texts, shared by every run. (2) `semantic-context/profile-source/run-<hex>/`. (3) `semantic-context/embedding-queue/run-<queue hex>/`. These are read-only list calls. The CLI output format was not replayed (it is AWS CLI, not repository code). | REAL-AWS |
