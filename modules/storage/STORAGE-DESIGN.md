# ScholarChain storage design (Phase 7)

Owner: storage-engineer. Scope: `modules/storage/**`. Region: `us-east-2` (from
`scholarchain.aws.region`; nothing in code names a region, bucket, table, endpoint or account).
Service limits below were read from the AWS documentation on 2026-11-17; each section cites its
pages. Revised after code review (round 2): findings M1 to M7, m1 to m10, and four human
decisions (local-only reader, mapped evidence pointers, top-metric seeds, sync list).

## 1. Roles of the stores

| Store | Holds | Source of truth? |
| --- | --- | --- |
| Ordinary S3 (`storage.s3.bucket`) | Run outputs, bulk-load files, lineage files, long text and generated profiles (`semantic-context`), oversized evidence bundles, provenance and manifests | Yes, for every batch artifact |
| Neptune (bounded subset) | Researcher, Work, Venue, Topic, Institution nodes; AUTHORED, COAUTHORED_WITH, PUBLISHED_IN, HAS_TOPIC, AFFILIATED_WITH edges | No: a rebuildable projection of the Phase 6 export |
| DynamoDB (6 tables) | Run ledger, artifact registry, evidence bundles and SUPPORTED_BY claim support, query sessions, RESOLVES_TO entity links, windowed researcher metrics | Yes for runtime records (ledger, bundles, sessions); caches otherwise |
| S3 Vectors (1 bucket, 5 indexes) | Embeddings plus compact filterable metadata; the text is referenced, not stored | No: rebuildable from S3 text |
| OpenSearch | Not used (section 9) | - |

## 2. Ports and adapters

Ports (`scholarchain.storage.ports`) are what rag and services consume. They never see SDK types.

| Port | Adapter (AWS) | Fake (tests in any module) |
| --- | --- | --- |
| `ObjectStore` | `s3.S3ObjectStore` | `fakes.InMemoryObjectStore` |
| `GraphReader` (+ `ReadQuery`, `neptune.GraphQueries`) | `neptune.NeptuneGraphReader.runtime` | a stub `NeptunedataClient` in tests |
| `GraphBulkLoadPreparation` | `loader.NeptuneBulkPrep` (DuckDB, loader-only) | - |
| `KeyValueTable` + typed stores (`dynamodb.Stores`) | `dynamodb.DynamoKvTable` | `fakes.InMemoryKvTable` |
| `VectorStore` | `vectors.S3VectorStore` | `fakes.InMemoryVectorStore` |
| `neptune.LoaderStatusPoller` | `neptune.NeptuneLoaderStatusPoller` | - |

`aws.AwsClients` is the only place that builds AWS clients: `url-connection-client`, the default
credential chain (runtime role or SSO profile; no key is read), SDK retries off (one retry layer,
section 7). Building a client makes no call (`WiringSuite`).

DuckDB isolation: every DuckDB class is in `scholarchain.storage.loader`; no other package
references it (`WiringSuite` scans the sources), and the build keeps DuckDB off the services
classpath (`checkServicesRuntimeClasspath`).

The fakes behave like the adapters. They share the condition semantics, the outcome
classification, the batch retry loop, the duplicate-key refusal, UTF-8 sort order and sparse
indexes. The contract suite (`KeyValueContract`) runs on the fake in `Test` and on DynamoDB Local
in `DockerTest`.

## 3. Ordinary S3

Key layout (`s3.S3Layout`), prefixes from `storage.s3.prefixes`:

```
<raw|curated|graph|semantic-context|reports|logs>/<dataset-or-stage>/run-<run hex>/<relative path>
.../run-<run hex>/_manifest.json     RunManifest: key, sha256, bytes (S3 objects), records, source URIs
.../run-<run hex>/_provenance.json   core Provenance (run-level sidecar)
curated/evidence-bundles/<bundle hex>.json   oversized evidence bundles (section 5)
```

- `logs/` is disposable: the bucket's lifecycle rule expires `logs/` after 90 days and
  `logs/storage-it/` after 1 day. **Nothing durable is written under `logs/`.** Provenance,
  run manifests and rejected-record files (which provenance cites) go under `reports/`, and data
  outputs go under their stage's own prefix (`graph/`, `curated/`, `semantic-context/`). This is
  checked by `WiringSuite` and by Phase6LoadsSuite.
- Versioned: the run segment is the core run ID, so no two runs share a key.
- Immutable and idempotent by SHA-256. `putImmutable` writes with `If-None-Match: *`
  (https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html) and sends
  `x-amz-checksum-sha256`, which S3 verifies on upload and stores. On 412 it reads the stored
  checksum (`HeadObject`, `ChecksumMode=ENABLED`). An equal checksum means `Unchanged`; a
  different one is a `Conflict`. An object without a full-object SHA-256 checksum (written by
  another tool, or a multipart composite `...-N`) falls back to the `sha256` user metadata. With
  neither it is a conflict ("no hash to compare"). Nothing overwrites, and the port has no delete.
- S3 `409 ConditionalRequestConflict` (a concurrent conditional write on the key) is retried.
- `head` maps 404 to `Right(None)` and **403 to `Left(StorageError.MissingOrForbidden)`**, without
  retrying (F4). When the caller's `s3:ListBucket` does not cover the key's prefix (the
  prefix-scoped roles in section 14), S3 answers 403 rather than 404 for a missing key
  (https://docs.aws.amazon.com/AmazonS3/latest/API/API_HeadObject.html), so a 403 means "missing
  or not permitted" and the two cannot be told apart. Reports say so instead of "unreadable".
- `list` follows continuation tokens past 1,000 keys, up to `maxKeys`.
- Long text and generated profiles go under `semantic-context/...`; vector metadata carries
  `textUri` and `textSha256` only.

## 4. Neptune

### 4.1 Bounded subset (human decisions)

`ports.NeptuneSubsetPolicy`, defaults `Default`:

- Seeds, deduplicated, each with its reasons, listed in `load-report.json` under `seeds`:
  - every researcher in `benchmark_pair` (`source`, `target`, `nodes`), reason `benchmark`;
  - every researcher in `path_hop` (`fromResearcherId`, `toResearcherId`), reason `path`;
  - the top `k` researchers of the baseline window by `topMetric`, reason
    `top-metric:<name>`. The default is **degree, k = 25**. Metrics:
    - `degree`: `researcher_metrics.distinctCoauthorCount`;
    - `weighted-degree`: `researcher_metrics.weightedDegree`;
    - `coreness`: `researcher_metrics.coreness`;
    - `bridge`: `researcher_bridge.participationCoefficient` among `selected = true` rows.
    Each ranks descending, with ties broken by ID ascending. The export has no PageRank column.
  The first two come from the primary role in every export window. The top-K is computed in
  DuckDB (`ORDER BY ... LIMIT k`).
- Hop: `coauthorHops` rounds (default 1, allowed 0 to 3) over baseline-window (`1000-2027`)
  COAUTHORED_WITH edges. Each frontier researcher keeps at most `maxNeighboursPerResearcher`
  (default 25) coauthors, by `jointPublicationCount` descending, then researcher ID ascending.
- Cap: `maxResearchers` (default 5,000) applies to the seeds and to the expanded subset.
  Exceeding it fails the preparation instead of truncating. Raising the cap is an expensive-scale
  change for the human.
- Loaded:
  - COAUTHORED_WITH edges of `windows` (default `1000-2027`, `2011-2015`, `2016-2020`,
    `2021-2025`) with both endpoints in the subset;
  - the AUTHORED and AFFILIATED_WITH edges of the subset;
  - the Work, Venue, Topic and Institution nodes, and the PUBLISHED_IN and HAS_TOPIC edges, that
    those reach.
  Role `primary-refined` only; `secondary-full` stays in S3.
- Command-line options of `loader.NeptunePrepMain`: `--hops`, `--max-neighbours`,
  `--max-researchers`, `--seed-metric`, `--seed-top-k`, `--windows`.

### 4.2 File format

openCypher CSV
(https://docs.aws.amazon.com/neptune/latest/userguide/bulk-load-tutorial-format-opencypher.html):

- UTF-8, RFC 4180.
- Node files: `:ID,:LABEL,<name>:<Type>...`. Relationship files:
  `:ID,:START_ID,:END_ID,:TYPE,<name>:<Type>...`.
- Types used: `String`, `Int`, `Long`, `Double`, `Bool`. An empty field means no value.
- Neptune openCypher has no list properties
  (https://docs.aws.amazon.com/neptune/latest/userguide/migration-opencypher-rewrites.html), so ID
  lists are one comma-joined `String`. An element that contains a comma (for example a DOI)
  rejects its whole row with `list-element-contains-comma: <field>: <value>`, and the rejection
  is counted. Nothing is dropped silently.
- Strings are always quoted.
- Rows are sorted by ID and the files carry no timestamp, so a re-run is byte-identical.

| File | `:ID` / `:LABEL` or `:TYPE` | Properties |
| --- | --- | --- |
| `nodes/researcher.csv` | `res:` / `RESEARCHER` | displayName, orcid, anchorSource, workCount, mentionCount, institutionIds, coreContractViolation, flaggedResearcherCount, metricsFlagScope; baseline metrics for bounded lookup: metricsWindowStart/End, publicationCount, distinctCoauthorCount, totalCoauthorOccurrences, averageCoauthorsPerPaper, maximumCoauthorsOnOnePaper, maximumTeamWorkCount, maximumTeamWorksUri (mapped, 4.3), weightedDegree, componentId, componentSize, coreness, communityId (context); sourceRunId |
| `nodes/work.csv` | `work:` / `WORK` | title, year, dois, venueIds, topicIds, sourceRecordCount, yearConflict, coreContractViolation, sourceRunId |
| `nodes/venue.csv`, `topic.csv`, `institution.csv` | `ven:` `topic:` `inst:` / `VENUE` `TOPIC` `INSTITUTION` | name and source keys (acronym; parentTopicId; rorId, countryCode), sourceRunId |
| `edges/coauthored_with.csv` | `edge:` / `COAUTHORED_WITH` | jointPublicationCount, firstCollaborationYear, lastCollaborationYear, windowStart, windowEnd, policyVersion, weight, representativeWorkIds, supportingWorksUri (the evidence pointer, mapped, 4.3) |
| `edges/authored.csv` | `AUTHORED` | year, mentionCount, minPosition |
| `edges/affiliated_with.csv` | `AFFILIATED_WITH` | mentionCount |
| `edges/published_in.csv`, `has_topic.csv` | `PUBLISHED_IN`, `HAS_TOPIC` | - |

Outside the load source (never uploaded to Neptune): `load-report.json`,
`rejected/rejected-records.jsonl`, `provenance/supporting-works-uri-mapping.jsonl`,
`provenance/maximum-team-works-uri-mapping.jsonl`.

### 4.3 Evidence pointers and the export-location KNOWN ISSUE

**KNOWN ISSUE (Phase 6, not edited by storage).** The manifest's `targetUri` and every
`supportingWorksUri` and `maximumTeamWorksUri` in the rows point at
`s3a://<phase6-bucket>/scholarchain/phase-06/export/...`. The Round 4 files actually live under
`s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export/...`. The manifest
pointers are therefore not real locations.

Mapping (`phase6.PointerMapping`): the loaders replace the manifest target root (from the
manifest's `targetUri`, normalised to `s3://`) with the **actual export root**, keeping the
partition path and the `#edgeId=` / `#researcherId=` fragment. The actual root is the required
argument `--actual-export-uri` of `NeptunePrepMain` and `actualExportUri` of `Phase6Loads.load`.
It is never a committed value, and no bucket name appears in source. Example:

```
manifest  s3a://<phase6-bucket>/scholarchain/phase-06/export/primary-refined/coauthor_supporting_work/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020#edgeId=edge:...
stored    s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export/primary-refined/coauthor_supporting_work/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020#edgeId=edge:...
```

- Only the mapped pointer is stored: in the COAUTHORED_WITH `supportingWorksUri`, the
  Researcher `maximumTeamWorksUri`, and ResearcherMetricCache `maximumTeamWorksUri`.
- The original manifest value is kept only as provenance. It goes into
  `provenance/supporting-works-uri-mapping.jsonl` (`inputSupportingWorksUri` next to
  `supportingWorksUri`), and the mapping is recorded in `load-report.json` (`pointerMapping`).
- A pointer that is not under the manifest target root is rejected, with
  `supporting-works-uri-unmapped` or `maximum-team-works-uri-unmapped`.
- `maximumTeamWorksUri` is parsed with its structure, as coauthor pointers are (N5): a
  `researcher_max_team_work` partition of the primary role and merge flag, in the owning row's
  window, with fragment `#researcherId=<the row's researcher>`. A `..` segment in any partition
  pointer is refused. A violation rejects the row with `maximum-team-works-uri-mismatch` or
  `malformed-maximum-team-works-uri`, in the Neptune preparation and in ResearcherMetricCache.
- The original team pointer is recorded only in
  `provenance/maximum-team-works-uri-mapping.jsonl` (`inputMaximumTeamWorksUri`).
- An actual root equal to `targetUri` is refused.
- Tests fail if any uploaded file, or any cached metric, still holds the target root.

### 4.4 Identifiers and validation

IDs are the Spark/core IDs, unchanged, and preparation recomputes every edge ID, rejecting any
mismatch:

- unwindowed edges: `StableIds.graphEdgeId(type, from, to, None, None)`, per the manifest
  `loaderRules`;
- COAUTHORED_WITH: `StableIds.coauthorEdgeId(ResearcherPair, window, policyVersion)`.

There is one directed COAUTHORED_WITH edge per pair and window, from `low` to `high`; queries
match it undirected.

COAUTHORED_WITH rejection codes:

- `non-canonical-pair`, `edge-id-mismatch`, `endpoint-not-in-load-set`;
- `missing-joint-publication-count`, `non-positive-joint-publication-count`;
- `first-after-last`, `year-outside-window`, `single-publication-year-range`;
- `missing-supporting-works-uri`, `malformed-supporting-works-uri`,
  `supporting-works-uri-unmapped`;
- `supporting-works-uri-mismatch`: the role, table, merge flag, window or fragment differs from
  the row;
- `supporting-works-count-mismatch`: the rows of the `coauthor_supporting_work` partition that
  match the fragment differ from `jointPublicationCount`;
- `list-element-contains-comma`.

Other edges: `malformed-edge-id`, `edge-id-mismatch`, `endpoint-kinds`,
`endpoint-not-in-load-set`. Nodes: `malformed-id`, `duplicate-id`,
`list-element-contains-comma`, `maximum-team-works-uri-unmapped`.

Input accounting: `inputRecordCount` counts each input row once, identified by
`(table, file, row index)`. A table read twice, such as `coauthor_edge` during expansion and
again for loading, does not double count, and two identical rows still count as two (N7).

### 4.5 Not bulk-loaded

| Record | Where | Why |
| --- | --- | --- |
| SUPPORTED_BY (`clm:` to `evd:`) | DynamoDB EvidenceBundle, `CLAIM#<clm>` items (`EvidenceBundleStore.putClaimSupport`) | Runtime records; core forbids runtime IDs as graph endpoints |
| RESOLVES_TO (mention to researcher) | DynamoDB EntityLinkCache + `curated/resolves-to/run-*/entity-links.jsonl` (`loader.Phase6Loads`) | Mentions are not exported as nodes, so the edge has no start node |
| DERIVED_FROM (`work_member` lineage) | `curated/derived-from/run-*/work-member.jsonl` only | Core DERIVED_FROM does not connect work to work; lineage is audit data, not a query path |

### 4.6 Loader request, idempotent re-run, status

`neptune.NeptuneLoaderRequest.build(source, bulkLoadConfig, region)`
(https://docs.aws.amazon.com/neptune/latest/userguide/load-api-reference-load.html) sets:

- `format=opencypher`;
- `iamRoleArn` from `storage.neptune.bulk-load-role-arn`;
- `mode=AUTO`;
- `failOnError=TRUE` (the input is pre-validated);
- `parallelism=MEDIUM` (LOW if `LOAD_DATA_DEADLOCK`);
- `updateSingleCardinalityProperties=TRUE`, `queueRequest=TRUE`, `userProvidedEdgeIds=TRUE`.

The source must lie under `storage.neptune.load-source-uri`. `toJson` is the HTTP body and
`cliArgs` are the arguments of `aws neptunedata start-loader-job`. No code starts a load; a human
does.

On a re-run of the same files, AUTO resumes and skips files already loaded. A later data version
under a new run prefix uses `mode=NEW` with single-cardinality updates. The loader never deletes
(section 11). Preparation rejects duplicate IDs, because Neptune picks one of them
non-deterministically. `LoaderStatusPoller.awaitTerminal(loadId, maxPolls, interval)` is bounded.

### 4.7 Runtime reads

`NeptuneGraphReader.runtime` refuses `read-only = false`. `ReadQuery.of` refuses a query that:

- contains a quote character (no inline literals);
- contains a comment, `//` or `/*` (F1): a comment could hide a `LIMIT` (`RETURN n // LIMIT 5`),
  split a relationship pattern so the bound check misses it (`-/**/[*]-`), or hold a `RETURN`
  that changes the count, so the text checked would not be the query that runs;
- uses one of the clauses `CREATE MERGE SET DELETE DETACH REMOVE DROP LOAD FOREACH CALL`;
- has a missing or unused `$parameter`;
- **is unbounded** (N4):
  - it must have no `UNION` (even with a LIMIT per branch) and exactly one `RETURN`, ending with
    `LIMIT n` or `LIMIT $p`, with the value in `[1, 500]`;
  - every `*` inside a relationship pattern (`-[...]-`) must have an explicit upper bound of at
    most 4 (`*1..3`, `*2`); a bare `*`, `*2..` or `*..` is refused;
  - a `*` elsewhere (`count(*)`, arithmetic, a list comprehension) is not a quantifier and is
    allowed.

The catalogue (`GraphQueries`) satisfies all of these.

## 5. DynamoDB

Limits: an item is at most 400 KB, and BatchWriteItem takes 25 requests and 16 MB, with no
conditions and no duplicate keys
(https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_BatchWriteItem.html). TTL:
https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/TTL.html.

Every item carries `contentSha256`, the SHA-256 of its business attributes. It excludes the
non-content attributes `dataVersion`, `expiresAt` and `runStartedKey`.

Core records are stored as validated core wire JSON in `payload`, plus key and index attributes.
Decoding re-runs core validation and checks that the keys agree.

The size guard `Item.sizeBound` (conservative) is checked before every call; above 400 KB the
result is `TooLarge`. **EvidenceBundle overflow:** a bundle whose item would exceed 350 KB is
written to S3 at `curated/evidence-bundles/<bundle hex>.json` (immutable, content-addressed).
Its item then holds `payloadUri` and `payloadSha256` instead of `payload`. `getBundle` fetches
the object, checks the hash and decodes it. Without an overflow store wired
(`Stores.from(..., bundleOverflow = Some(BundleOverflow(objects, prefix)))`), `putBundle` returns
`TooLarge`.

| Table | Access patterns | PK / SK | GSI (projection ALL) | Writes | TTL |
| --- | --- | --- | --- | --- | --- |
| RunLedger | run state by run ID; **most recent runs of a stage, newest first** | `runId` / - | `stage-startedKey-index` (`stage`, `startedKey`), queried descending | `begin`: create; or replace a `failed` entry; or take over a `started` entry whose `startedKey` is older than the lease (default 6 h); `finish`: only from `started`; same content is accepted | none (audit trail) |
| EntityLinkCache | researcher of a mention; mentions of a researcher | `mentionId` / - | `researcherId-index` (`researcherId`, `mentionId`) | single: versioned; bulk: BatchWriteItem of deduplicated items (pure function of row + `dataVersion`) | none: rebuildable, but an expired link would break runtime lookups until the next reload |
| QuerySession | turns of a session in order; one turn | `sessionId` / `turnKey` = `TURN#<6 digits>` | - | create-once | `expiresAt` = createdAt + 7 days (default): conversational scratch, nothing references it |
| EvidenceBundle | bundle by ID; claims a bundle supports | `bundleId` / `recordKey` = `BUNDLE` or `CLAIM#<clm>` | - | create-once; a claim only if the bundle exists and holds every cited `evd:`; S3 overflow above 350 KB | none: answers cite bundles |
| ArtifactRegistry | one artifact of a run; **latest runs of an artifact name, newest first**; artifacts of a run | `artifactName` / `runId` | `artifactName-runStartedKey-index` (`artifactName`, `runStartedKey`), queried descending; `runId-index` (`runId`, `artifactName`) | create-once (`runStartedKey` = the producing run's ledger start) | none |
| ResearcherMetricCache | metrics of a researcher in a window; all windows | `researcherId` / `windowKey` = `W#<start>-<end>` | - | versioned | none |

`startedKey` and `runStartedKey` are 13-digit zero-padded epoch milliseconds. They are
fixed-width and therefore sortable as strings, which ISO-8601 text is not: `...00Z` sorts after
`...00.5Z`.

Conditions (`dynamodb.ConditionSemantics`). A condition only accepts or refuses. When it accepts,
the whole incoming item is written, as PutItem does.

- create-once: `attribute_not_exists(pk) OR contentSha256 = :h`
- versioned: `attribute_not_exists(pk) OR dataVersion < :v OR (dataVersion = :v AND contentSha256 = :h)`
- transition: `attribute_exists(pk) AND (status IN (:f..) OR contentSha256 = :h)`
- begin with lease: `attribute_not_exists(pk) OR status IN (:failed) OR contentSha256 = :h OR (status = :started AND startedKey < :cutoff)`

**Outcome (`classify`, shared by the fake and the adapter):**

- `Created`: there was no item.
- `Unchanged`: every stored attribute equals the incoming one, with numbers compared in the
  form DynamoDB stores them (see below).
- `Updated`: any other accepted write, including a higher `dataVersion` with identical content,
  and a changed `expiresAt`.

The adapter reads the old item with `ReturnValues=ALL_OLD`. A conditional-check failure is read
back and reported as a `Conflict` with its reason.

**Number text.** DynamoDB stores `N` values canonically and returns them that way. Against
DynamoDB Local, `1.0` came back as `1`, `007` as `7`, `1.50` as `1.5`, `1E+2` as `100`, and
`-0.0` as `0`. Numbers nested in `L`/`M` came back as sent. Comparing raw text made every
identical replay of a `ResearcherMetricCache` item, whose Double attributes are written as `1.0`
and `3.0`, report `Updated`. The rule (`AttrValue.canonicalNumber`): no exponent, no leading
zeros, no trailing fractional zeros, and zero as `0`. Numbers use this form everywhere:

- `AttrValue.num(Double)` writes it;
- the adapter sends it and reads it back;
- the content hash uses it, so `1.0` and `1` hash alike;
- `classify` and the batch `dedupeByKey` compare `Item.normalised` on both sides;
- the in-memory fake stores items normalised, so a caller that depends on its own number text
  fails in Test as it would against DynamoDB.

The shared contract test "numbers are stored in DynamoDB's canonical form" runs against both
the fake and DynamoDB Local.

**Number limits (R1, R2).** DynamoDB numbers have at most 38 significant digits. A nonzero
magnitude must lie from `1E-130` to `9.9999999999999999999999999999999999999E+125`, the same
range negative, and zero is allowed
(https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/HowItWorks.NamingRulesDataTypes.html).

- `AttrValue.checkNumber` is the one check. It is total and never throws: a scale overflow such
  as `100E+2147483647` is refused, as is text over 1,000 characters.
- It checks the range before calling `toPlainString`, so `1E+999999999` is never expanded into a
  huge string.
- Whitespace is not trimmed.
- `canonicalNumber` returns invalid text **unchanged**, so comparison and hashing stay total.
- Invalid text never reaches DynamoDB. `KeyValueTable.checkWritable` (key, 400 KB bound,
  `checkNumbers` at any depth) runs on `put` and `batchPut` in both the adapter and the fake,
  before any call. Both refuse with the same `StorageError.InvalidRecord(<table>, [<path>:
  <reason>])`.
- `num(Double)` throws `IllegalArgumentException` for a Double outside the range (`1e300`,
  `1e-200`), as it does for NaN.
- The ResearcherMetricCache codec checks its Doubles with `checkDouble` first and returns
  `InvalidRecord`.
- The shared contract test "number limits" stores the boundary values and refuses values just
  outside them. It runs on both the fake and DynamoDB Local.

**Types read back (R4).** The item model holds S, N, BOOL, NULL, L and M, and `toSdk` writes only
those. `DynamoAttrs.fromSdk` refuses SS, NS, BS, B and an unset or unknown type, giving the
attribute path, and never maps them to another type.

- `get` and `query` return `InvalidRecord` for such an item.
- On `put`, the write has already been accepted when `ALL_OLD` arrives. An old item holding such
  a type necessarily differs from the incoming one, so the outcome is `Updated`.

**Transition note for items written before the canonical-number fix (R3):**

- (a) A ResearcherMetricCache item written before this fix whose Double attribute was whole-valued
  (`averageCoauthorsPerPaper` or `weightedDegree` written as `1.0`, `3.0`) has a contentSha256
  computed from that text. It differs from the hash the fixed codec computes (`1`, `3`).
- (b) A same-version replay of such an item is therefore refused as a `Conflict`: "version N
  exists with different content".
- (c) The remedy is to reload those metrics with `dataVersion + 1`. A higher version is accepted
  and overwrites the item with the new hash. Nothing is deleted.
- (d) A human can check whether any such items exist with a read-only
  `aws dynamodb scan --table-name <ResearcherMetricCache table> --select COUNT`. A count of 0
  means nothing to migrate. For a nonzero count, reload at `dataVersion + 1`.
- As of this fix, no AWS DynamoDB table exists yet (Terraform has not been applied), so no
  stored item is affected. The note applies only if items are written by a build from before
  this fix.

**Lease (M1, N1):** a run killed while `started` would otherwise block every rerun with the same
deterministic ID. `begin` takes it over once `startedAt` is older than the lease (6 hours by
default, set by `ledgerLeaseMillis`). Inside the lease it is refused as a live run. The check
runs in the condition, so two racing takeovers cannot both win.

`finish` must also **own** the lease. Its condition adds `startedKey = :mine`, where `:mine` is
the key of the entry this run began. A run slower than the lease that was taken over gets
`StorageError.LeaseLost` when it finishes, and the new owner's entry is left as it is. Its
outputs are immutable and versioned by run ID, so nothing it wrote is lost. The new owner
records the outcome.

If recording a failure itself fails, the error is returned as `RecordingFailed(original,
ledger)` and never dropped.

**GSI reads are eventually consistent (N6).** `RunLedgerStore.byStage`
(`stage-startedKey-index`), `ArtifactRegistryStore.latest` (`artifactName-runStartedKey-index`),
`ArtifactRegistryStore.byRun` (`runId-index`) and `EntityLinkCacheStore.byResearcher`
(`researcherId-index`) query global secondary indexes. DynamoDB GSIs support only eventually
consistent reads, so a write made a moment ago may not appear yet, and a just-changed status may
show its previous value.

What callers should do:

- Treat a GSI read as a listing for discovery or display, never as proof of the current state.
- To act on a run or an artifact, re-read it by its key on the base table (`RunLedgerStore.get`,
  `ArtifactRegistryStore.get`, `EntityLinkCacheStore.get`), which is strongly consistent, and
  decide on that.
- A loader that just wrote and needs to see its own write uses the key it wrote, not the index.
- If an expected entry is missing from a listing, retry after a short delay (on the order of a
  second) before concluding it is absent.

Base-table `get` and `query` are strongly consistent (`ConsistentRead=true`).

DynamoDB semantics the fake reproduces:

- string keys ordered by UTF-8 bytes;
- sparse GSIs (an item lacking the index's key attributes is not in the index);
- duplicate keys in one BatchWriteItem refused;
- rewrite on any accepted write.

DynamoDB Local is the check for these; the DockerTest run of the contract suite is pending a
human run with Docker.

## 6. S3 Vectors

Limits (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-limitations.html):

| Limit | Value |
| --- | --- |
| Dimension | 1 to 4,096 |
| Filterable metadata per vector | 2 KB |
| Total metadata per vector | 100 KB on `ENHANCED`, 40 KB on `CLASSIC` indexes (checked 2026-11-18) |
| Metadata keys per vector | 50 |
| Non-filterable keys per index | 10 |
| PutVectors / DeleteVectors per call | 500 vectors |
| GetVectors per call | 100 |
| Request payload | 20 MiB |
| Rate per index | about 1,000 put/delete requests and 2,500 vectors per second |
| topK | up to 10,000, 100 results per page |
| Filter constraints per query on ENHANCED indexes | 100 (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-metadata-filtering.html) |

Non-filterable keys cannot change after an index is created.

Indexes (`vectors.VectorIndexCatalog`):

- names: `researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`,
  `collaboration-path-v1`, `topic-institution-summary-v1`;
- each is `float32`, 1024 dimensions (Voyage `voyage-4-lite`, from `rag.embedding`), cosine;
- index mode `ENHANCED`, because the bucket is created after 2026-09-30
  (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-index-mode.html);
- no full-text keys in v1.

`VectorIndexCatalog.verify` compares a live index with its spec (dimension, metric,
non-filterable keys, **index mode and data type**) and reports differences; it never repairs. A
mode the service does not report is listed as a difference, not assumed.

Metadata (`vectors.VectorMetadataCodec`, core `VectorMetadata` v1):

- Filterable: `documentType`, `researcherId`, `windowStart`, `windowEnd`, `sourceDataset`,
  `topicIds` (list), `institutionIds` (list), `communityId`.
- Non-filterable (7 of 10, fixed per index): `textUri`, `textSha256`, `embeddingModelVersion`,
  `runId`, `entityId`, `chunkOrdinal`, `schemaVersion`.
- Budget rule:
  1. Sort each list and keep at most 16 elements.
  2. While the filterable JSON is over 2,048 bytes, drop the last element of the longer list
     (`topicIds` on a tie).
  3. If it is still over with both lists empty, reject.
  Every truncation is reported per key.
- **A list key with no values is omitted, never sent as `[]`** (human-approved contract change,
  Phase 7 follow-up). S3 Vectors refuses an empty array anywhere in a vector's metadata:
  `ValidationException: Invalid record for key <key>: Empty arrays are not allowed in metadata`,
  fieldList path `vectors[<i>].metadata` (confirmed by the human's rerun of
  `sbt storage/It/test`; **not** in the AWS documentation). `VectorMetadataCodec.omitEmptyLists`
  drops every key whose value is an empty array from every document the codec produces, so a
  list key added later, filterable or not, is covered too. `null` is never encoded either: an
  absent `researcherId` or `communityId` is left out.
- Decoding reports each missing or malformed key and then runs the core contract. The one
  exception is a list key (`topicIds`, `institutionIds`): **a missing list key means no values**
  and decodes to the empty list. A list key that is present must hold a non-empty list of
  strings; a non-list, `null`, an object, a non-string item, or an explicit `[]` is malformed.
  An explicit `[]` is malformed rather than read as empty because the service cannot hold it, it
  would be a second spelling of "no values" that filters treat differently (`$exists`), and
  reporting it makes the writer rewrite the vector in the one canonical form (listed in
  `replaced`). The skip-unchanged comparison is on decoded values, so a stored vector without
  the list keys equals new metadata with empty lists and is skipped on replay.
- The core `VectorMetadata` record and its golden JSON (`modules/core`) are not affected: core's
  wire format is upickle JSON of the record, separate from this S3 Vectors metadata layout, and
  core still models "no values" as an empty `Seq`.

Record rules (`vectors.S3VectorsRules`: one rule set shared by the writer's pre-send check, the
in-memory fake, and the in-process test endpoint; checked 2026-11-18). "Documented" quotes the
AWS page; "conservative" means the documentation is silent, so the writer avoids the shape and
the fakes do **not** claim the service refuses it.

| Rule | Source | Writer (pre-send) | Fake / test endpoint |
| --- | --- | --- | --- |
| No empty array in metadata | Confirmed live (message above); undocumented | omitted by the codec; `preSendViolations` rejects | refused with the service's message and path |
| String, number, boolean, list values only | Documented: "S3 Vectors supports string, number, boolean, and list types of metadata" (metadata-filtering) | conservative check (no `null`, no nested object) | not refused (whether the service refuses null or an object is undocumented) |
| List item types, mixed types, item count | Undocumented | conservative: items are non-empty strings, numbers or booleans of one type; at most 16 per list (budget rule) | not refused |
| Empty string | Undocumented | conservative: refused (core contract also requires tokens) | not refused |
| Non-finite metadata number | Undocumented (JSON cannot carry it) | conservative: refused (all numbers are `Int`) | not refused |
| Key name length | Documented for non-filterable keys: "must be 1 to 63 characters long" (s3-vectors-indexes) | conservative: applied to every key | `declare` refuses non-filterable names outside 1 to 63 |
| 50 keys per vector | Documented (limitations) | refused | refused |
| 10 non-filterable keys per index | Documented (limitations) | spec has 7 (test) | `declare` refuses more than 10 |
| Filterable metadata 2 KB | Documented (limitations); how bytes are counted is undocumented | fitted, then checked, by compact-JSON UTF-8 bytes (an over-estimate) | refused by the same over-estimate (at least as strict as the service) |
| Total metadata 40 KB `CLASSIC` / 100 KB `ENHANCED` | Documented (limitations) | checked at 40 KB (the writer does not know the mode) | refused per declared index mode (unknown mode: 40 KB) |
| Vector data finite (no NaN, Infinity) | Documented: "Invalid values such as NaN (Not a Number) or Infinity aren't allowed." (PutInputVector) | rejected | refused, path `vectors[<i>].data` |
| No zero vector for cosine | Documented: "For the `cosine` distance metric, zero vectors (vectors containing all zeros) aren't allowed." (PutInputVector) | rejected when the index spec's `distanceMetric` is `DistanceMetric.Cosine` (no default) | refused on cosine indexes |
| Vector key 1 to 1,024 characters | Documented (PutInputVector) | rejected | refused |
| Dimension equals the index's | Documented (PutInputVector) | rejected | refused |

Only the empty-array message is the service's wording; the fakes' other messages are their own.
A refusal from the fake or the test endpoint refuses the whole request, as PutVectors does, so
the writer's bisection still isolates the offending vector.

Writer (`vectors.VectorBatchWriter`), per document:

- Checks, each failure rejecting the document with a reason:
  - the core contract;
  - dimension and finite values; not a zero vector when the index spec's `distanceMetric` is
    `DistanceMetric.Cosine` (the writer takes its index name, dimension, and metric from one
    `VectorIndexSpec`, with no default metric, so a euclidean index accepts an all-zero vector
    and a misspelt metric cannot exist); vector key 1 to 1,024 characters;
  - `textUri` in the runtime bucket under `semantic-context`, with a stored SHA-256 equal to
    `textSha256`;
  - the budget fit;
  - the pre-send check of the encoded document (`VectorMetadataCodec.preSendViolations`: the
    record rules table above, service and conservative rules), reported as "metadata refused
    before sending: ...".
- Duplicates in one batch: identical copies collapse to one; different text under one key
  rejects every copy.
- Against the index:
  - if the **whole stored metadata** equals the new metadata, the vector is skipped;
  - same text and model with other metadata changed (community, topics, window, run) is
    rewritten and listed in `metadataUpdated` (M7a);
  - same text with a new model is re-embedded and listed in `replaced`;
  - a different `textSha256` is rejected, unless `OnTextChange.Replace`;
  - malformed stored metadata is replaced.
- Writing: batches of `batchSize` (default 100, max 500), rate-limited, each retried by the
  shared policy (M7b, N2):
  - Only a **vector-specific** refusal (HTTP 400 `ValidationException`, or an invalid or
    oversized record) is **bisected**: the good vectors land, and each offending vector is
    rejected with the store's reason.
  - Every other error is **systemic** and stops the write at once, with `failure` set and the
    remaining vectors in `notAttempted`; no vector is rejected for it. Systemic errors include
    401/403 `AccessDenied`, 404 `NotFound` (mapped by `S3VectorStore` to `StorageError.NotFound`),
    retries exhausted, and any unknown error.
  - Bisection stops as systemic only when no vector of the current top-level batch has been
    accepted at any level and the wholly refused sub-batch has at least
    `VectorBatchWriter.MinSystemicSplit` (4) vectors (F2). So a batch the store refuses wholesale
    stops after a bounded number of calls (16 bad vectors: 9 calls), while a few genuinely bad
    vectors that end up together (a split down to two bad neighbours) are rejected one by one
    and the write continues.
  - **Wholesale refusal of a small write (fix after the first AWS integration run).** A write in
    which the store refused every vector it was sent (at least 2) and accepted none ends with
    `failure` set (`VectorBatchWriter.wholesaleRefusal`), carrying the first refusal's reason.
    The refused vectors stay listed in `rejected`. Before this fix, a write of fewer than
    `MinSystemicSplit` vectors that the store refused wholesale ended with `failure = None` and
    `written = 0` (3 vectors: 5 PutVectors calls, 3 rejections), which reads as success. One
    refused vector alone, or a refusal with other vectors landing, stays a plain rejection.
- Reading existing keys (the skip pre-check) uses GetVectors with `returnMetadata = true`. The
  GetVectors reference
  (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_GetVectors.html, checked
  2026-11-18) documents the request and that `returnData` and `returnMetadata` default to false.
  `GetOutputVector` (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_GetOutputVector.html)
  has a required `key` and optional `data` and `metadata`. The reference does **not** say how a
  requested key that does not exist is answered, and neither do the CLI reference, the user
  guide pages on inserting vectors, metadata filtering, index mode, or limits. The writer is
  correct under both shapes the response model allows: the key is left out (what the fakes do),
  or it comes back key-only. In SDK 2.57.8 a key-only entry's `metadata()` is `null`. Because
  the request asks for metadata, the adapter treats a key-only entry exactly like an omitted key
  and does not return it (`VectorStore.get` contract), so the writer counts it as a **new**
  write, not as `replaced`. (Before the Phase 7 follow-up the adapter decoded it as `Left` and
  the writer listed every fresh key in `replaced` as "malformed, overwrite", so a first load
  claimed overwrites of vectors that never existed.) Why "new" and not "replaced": a key-only
  entry cannot be told apart from an absent key, and a vector stored without any metadata
  (metadata is optional in S3 Vectors) cannot come from this writer, since every PutVectors here
  carries the full metadata contract. If such a vector were written by something else, it is
  overwritten and reported in `written`/`writtenKeys` (the provenance still names the key), not
  in `replaced`. Present-but-malformed metadata is still decoded as `Left` and listed in
  `replaced`. A missing key is never skipped as unchanged. `S3VectorsWireSuite` runs this
  through the real SDK client and asserts `replaced == Nil` on a first write under both shapes.
- A `ValidationException` (HTTP 400) from S3 Vectors carries a `fieldList` of `path` and
  `message` entries
  (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_PutVectors.html, Errors;
  https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_ValidationExceptionField.html;
  model classes `ValidationException` and `ValidationExceptionField` in SDK 2.57.8). The adapter
  appends up to 10 entries to the error text (`S3VectorStore.validationMessage`, at most 2,000
  characters, count first), keeping the `ValidationException` prefix that the writer bisects on,
  so a rejection names the offending field.
- A text object whose `HeadObject` answers 403 is rejected as "missing or forbidden" (F4, see
  section 3), not as "unreadable" or "does not exist".
- `write` always returns a `VectorWriteReport` with `writtenKeys`, `rejected`, `notAttempted` and
  `failure`.

Phase 7 embeds nothing; tests use deterministic fake vectors.

Queries: `MetadataFilter` (`Eq`, `EqNum`, `In`, `Gte`, `Lte`, `Exists`, `And`) works on
filterable keys only, with at most 100 constraints. An empty `$in` or `$and` is refused at any
depth. `$eq` on a list matches any element. The adapter follows `nextToken`.

Filter semantics for a list key with no values (`topicIds`, `institutionIds`; the key is not
stored, see the metadata rules above):

- `$eq` / `$in` on the key never match such a vector. The documentation describes them as
  comparisons against the stored value ("When comparing with an array metadata value, returns
  true if the input value matches any element in the array"), and there is no value to compare.
  The fake (`MetadataFilters.matches`) matches nothing for a missing key.
- `$exists: false` (`MetadataFilter.Exists(key, present = false)`) matches it. The
  documentation: "The `$exists` filter matches vectors that have a "genre" metadata key,
  regardless of the value that's stored for that metadata key" (operator input type: Boolean).
  The page shows only the `true` example; `false` selecting the vectors without the key is the
  reading of a Boolean existence check, not a quoted example. The fake implements exactly
  presence or absence.
- `$ne` / `$nin` on a missing key: **undocumented**. The page defines `$ne` as "Not equal
  comparison" and `$nin` as "Match none of the values in array", and does not say whether a
  vector without the key matches. ScholarChain does not offer them (`MetadataFilter` has no
  `Ne`/`Nin`); a caller that needs "does not have topic X" should filter the returned metadata
  in the application (a vector without the key has no topic X). Do not rely on `$ne`/`$nin` for
  vectors that may lack the key.
- No storage query relies on matching an empty list (checked: `rag` and `services` have no
  `MetadataFilter` use yet; storage's own queries filter on scalar keys).

## 7. Retry policy, batch sizes, rate bounds

One policy, `retry.RetryPolicy.Default`: 6 attempts, base 100 ms, cap 5 s, full jitter
(delay = `min(cap, base * 2^(n-1)) * u`, with `u` uniform). SDK retries are off.

Retryable (`RetryClassifier`):

- throttling errors, HTTP 429 and 5xx;
- S3 `409 ConditionalRequestConflict`;
- SDK client I/O errors;
- `TransientStoreFailure`.

Never retried: every other 4xx.

**Batch budget (M2):** one BatchWriteItem chunk makes **at most `maxAttempts` (6) calls in
total** (`dynamodb.BatchRetry`). A call that throws a retryable error and a call that returns
unprocessed items each use one attempt; there is no nested retry.

| Path | Batch | Calls per batch | Rate bound |
| --- | --- | --- | --- |
| DynamoDB BatchWriteItem | 25 items | at most 6 | sequential |
| DynamoDB conditional writes | 1 item | at most 6 | sequential |
| S3 Vectors PutVectors | 100 (max 500) | at most 6 per (sub)batch; bisection only for vector-specific refusals, stopped when both halves fail | `RateLimiter`, caller-set; integration suite 2 calls/s |
| S3 Vectors GetVectors | 100 keys | at most 6 | sequential |

## 8. Idempotency and provenance

Idempotency, store by store:

- S3: immutable keys under the run ID; equal content is a no-op.
- Neptune files: deterministic bytes, stable IDs, and AUTO or NEW plus single-cardinality
  updates.
- DynamoDB: create-once, versioned and transition conditions; batch items are deduplicated pure
  functions of their inputs.
- S3 Vectors: stable keys (`StableIds.vectorKey`); a vector whose metadata is fully unchanged is
  skipped.
- Runs: the run ID is a function of stage, commit, dataset, manifest checksum, configuration and
  input URIs, so a re-run has the same ID. `LoadRecorder.succeeded` stops a re-run of a succeeded
  run. A failed run restarts, and a dead `started` run is taken over after the lease.

Provenance (`provenance.LoadRecorder`, `LoadFacts`). Every loader records:

- the dataset ID;
- the manifest checksum (the SHA-256 of `export-manifest.json`);
- the stage, git commit and configuration hash;
- the input URIs: the **actual** export root, even when the rows come from a local sync;
- the output URIs;
- input, output and rejected counts, and the rejected-record URIs;
- counters, including `rejected.<source>:<reason>` and `read.<table>`.

It writes `_provenance.json` and `_manifest.json`, one ArtifactRecord per output, and RunLedger
`started` then `succeeded` (or `failed`).

Manifest entries never carry `bytes=-1` or an empty hash:

- S3 objects carry their byte size and SHA-256.
- DynamoDB outputs carry the item count and a digest: the SHA-256 of the written items' sorted
  `contentSha256` values joined by newlines. They carry no byte size.

The Neptune preparation records the same facts in its local `load-report.json`, together with
the seeds, the pointer mapping and the codec allowlist.

## 9. OpenSearch: not used (human decision)

- No measured hot tier: no latency or throughput measurement shows S3 Vectors plus DynamoDB is
  too slow.
- S3 Vectors ENHANCED indexes support BM25 full-text and hybrid search natively
  (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-hybrid-search.html).
- OpenSearch would be an undocumented second source of truth, with its own synchronisation, and
  would add cost.

`storage.opensearch.enabled = false` wires no adapter (`OpenSearchWiring.adapter` returns
`None`); `true` is refused with `Unsupported`.

## 10. Reading the Phase 6 export (loader-only, local directory only)

`loader.ParquetExportReader` reads only a **local directory** synced by a human from the Round 4
export prefix (section 12), at
`<root>/primary-refined/<table>/includeProbabilisticMerges=false/windowStart=<s>/windowEnd=<e>/*.parquet`.

Refused roots: `s3://`, `s3a://` or any other URI ("run `aws s3 sync` first"), any `..` segment,
and quote characters. There is no S3 read path. No DuckDB extension is installed or loaded:
`autoinstall_known_extensions` and `autoload_known_extensions` are off. This removes the `aws`
extension advisory (GHSA-g2r8-97m7-62w9 / CVE-2026-58139) and every runtime download. There is
no general Parquet ingestion path. Unwindowed tables are read from the baseline filing partition
only.

**Parquet codec gate (CVE-2026-111497).** DuckDB is affected up to and including 2.0.0 by an
out-of-bounds write in its Brotli decoder. The advisory reports CVSS 4.0 score 9.2, from OSV, as
relayed by the orchestrator's advisory review; there is no fixed DuckDB or duckdb_jdbc release,
and 1.x is also affected. For every read:

1. Each input file without a valid copy is copied into the reader's owner-only run directory
   (`scholarchain-parquet-*` under `java.io.tmpdir`), keeping its partition path. The copy's size
   and SHA-256 are recorded.
2. The new copies' footers are inspected with `parquet_metadata(...)`, which reads metadata only
   and decompresses no page.
3. If any column chunk uses a codec other than **SNAPPY** or **UNCOMPRESSED**, the whole input is
   refused, with a `disallowed-codec` rejected-file record naming the export-relative path. Those
   copies are deleted, and no row scan runs.
4. Immediately before every scan, each copy's size and SHA-256 are **re-verified**. A changed
   copy refuses the read. The scan reads exactly those copies.

A copy is reused within one run (N3: coauthor_edge is read once per expansion hop and again for
loading) only while the original's size and modification time are unchanged. Otherwise it is
copied and checked again, so a file swapped after the check is never read and is re-checked on
the next read (M5). BROTLI is always refused. ZSTD and GZIP are not needed, because Spark's
default codec is snappy and `modules/spark` sets none, so they stay refused.

**Temporary disk (N3).** The run directory holds one copy of every distinct Parquet file read in
the run, so plan free space in `java.io.tmpdir` of about the total size of the synced partitions
(section 12). coauthor_edge and coauthor_supporting_work dominate. Each file is copied once per
run, not once per hop. Hashing before each scan reads the copies again (sequential I/O) but
writes nothing.

Cleanup:

- A copy that fails partway deletes the run directory and every partial copy.
- `close()` deletes the run directory.
- A JVM shutdown hook deletes it if `close()` never runs.
- `open` deletes stale `scholarchain-parquet-*` directories that this OS user owns and that have
  not been touched for 24 hours. An active reader touches its directory before copying, before
  each scan and after each scan, so it does not look stale while in use.
- If the run directory disappears while the reader is open (for example another process's
  cleanup removed it), the next read forgets the cached copies and creates a fresh directory
  with owner-only permissions (0700), never the umask default, then copies and checks again (F3).
- After a hard kill (SIGKILL), the directory is left until the next `open` after 24 hours, or a
  human removes it.

**Input accounting (N7).** Rows carry `_file` (export-relative path) and `_row` (row index in
that file), from DuckDB's `filename` and `file_row_number`. Input counts are distinct
`(table, file, row index)`, so true duplicate rows count twice and no row content is held for
counting.

The tests cover:

- a Brotli export;
- a mixed-codec partition;
- a single-column Brotli file;
- a Brotli file whose data pages are overwritten with garbage (refused by the footer check, so
  the pages are provably never decompressed);
- a swap after the check, and the re-check on the next read.

duckdb_jdbc 2.0.0.1 read the fixture Parquet (arrays, structs, nulls, hive partitions) correctly.

## 11. Cleanup procedures (human-run; agents never delete)

- **Neptune:** the cluster runs in create, load, test, destroy bursts. Destroy is a Terraform
  operation run by the human. To clear data without destroying the cluster, use the Neptune fast
  reset (`neptune-db:ResetDatabase`), human-run.
- **S3:** run outputs are immutable and versioned by run ID. Delete an abandoned run's
  `.../run-<hex>/` prefix (human).
- **DynamoDB:** QuerySession expires by TTL. For other tables, delete the items of an abandoned
  run by its `runId`, using the ArtifactRegistry `runId-index` and the RunLedger key (human).
- **S3 Vectors:** delete a run's keys (from the run manifest) with DeleteVectors, or retire an
  index by moving to `-v2` and deleting the old index through Terraform (human).
- **Integration suite:**
  - It deletes exactly the DynamoDB items (RunLedger and ArtifactRegistry, the only tables it
    writes) and vectors it created, logged as `cleanup:` lines.
  - It **never deletes S3 objects**: the integration role has no `s3:DeleteObject`. All of its
    objects, including the vector texts, go under `logs/storage-it/<runTag>/` and expire through
    the 1-day lifecycle rule. `semantic-context/storage-it/` is no longer used.
  - `afterAll` runs every cleanup step even if one fails, always closes the clients it opened,
    always checks the bounds, and then reports any failure.
  - After `DeleteVectors` it checks the exact keys with `GetVectors` (up to three reads, one
    second apart) and fails the suite with the run tag and every leftover key if any remains.
  - The S3 Vectors test writes to the dedicated test index named by
    `SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX` (refused if it names a configured runtime index). Without
    one it writes to the live ResearcherProfile index only with
    `SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1`, and otherwise it is skipped with a message.
    The `-Dscholarchain.it.vectorIndex` / `-Dscholarchain.it.allowLiveIndexWrites=true` forms are
    read too, but reach the forked It JVM only if the build forwards them. The run tag and the
    vector keys are printed before the write.
  - If a run is interrupted, a human deletes RunLedger and ArtifactRegistry items whose stage is
    `storage-it`, and vectors whose `sourceDataset` is `storage-it`. The S3 objects expire by
    themselves.
- **Phase6Loads rejected records:** these are under `reports/<stage>/run-<hex>/`, next to the
  provenance that cites them, so they are durable and not deleted by any lifecycle rule.

## 12. Sync list and running a load (human steps)

**Tables and partitions read** (`NeptuneBulkPrep.TablesRead`, `Phase6Loads.Tables`):

| Table | Partitions | Read by |
| --- | --- | --- |
| benchmark_pair, path_hop | all four windows (seeds) | NeptunePrepMain |
| coauthor_edge, coauthor_supporting_work | all four windows (load windows; baseline also for expansion) | NeptunePrepMain |
| researcher_metrics, researcher_community | all four windows (baseline: Neptune node metrics and top-K seeds; every window: ResearcherMetricCache) | NeptunePrepMain, Phase6Loads |
| researcher, authored, affiliated_with, work, published_in, has_topic, venue, topic, institution | baseline `1000-2027` only (unwindowed) | NeptunePrepMain |
| resolves_to, work_member | baseline `1000-2027` only (unwindowed) | Phase6Loads |
| researcher_bridge | baseline `1000-2027` only, **only with `--seed-metric bridge`** | NeptunePrepMain |

Not needed: every other table, all of `secondary-full`, `_provenance.json` and `_SUCCESS`. If
`--windows` narrows the load windows, drop the matching window lines for coauthor_edge,
coauthor_supporting_work, researcher_metrics and researcher_community. Keep all four windows for
benchmark_pair and path_hop.

**Sync commands** (replace `<phase6-bucket>`; `./phase6-round4` becomes `--export-root`):

```
aws s3 sync \
  "s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export/primary-refined/" \
  "./phase6-round4/primary-refined/" \
  --exclude "*" \
  --include "benchmark_pair/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "benchmark_pair/includeProbabilisticMerges=false/windowStart=2011/windowEnd=2015/*.parquet" \
  --include "benchmark_pair/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020/*.parquet" \
  --include "benchmark_pair/includeProbabilisticMerges=false/windowStart=2021/windowEnd=2025/*.parquet" \
  --include "path_hop/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "path_hop/includeProbabilisticMerges=false/windowStart=2011/windowEnd=2015/*.parquet" \
  --include "path_hop/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020/*.parquet" \
  --include "path_hop/includeProbabilisticMerges=false/windowStart=2021/windowEnd=2025/*.parquet" \
  --include "coauthor_edge/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "coauthor_edge/includeProbabilisticMerges=false/windowStart=2011/windowEnd=2015/*.parquet" \
  --include "coauthor_edge/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020/*.parquet" \
  --include "coauthor_edge/includeProbabilisticMerges=false/windowStart=2021/windowEnd=2025/*.parquet" \
  --include "coauthor_supporting_work/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "coauthor_supporting_work/includeProbabilisticMerges=false/windowStart=2011/windowEnd=2015/*.parquet" \
  --include "coauthor_supporting_work/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020/*.parquet" \
  --include "coauthor_supporting_work/includeProbabilisticMerges=false/windowStart=2021/windowEnd=2025/*.parquet" \
  --include "researcher_metrics/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "researcher_metrics/includeProbabilisticMerges=false/windowStart=2011/windowEnd=2015/*.parquet" \
  --include "researcher_metrics/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020/*.parquet" \
  --include "researcher_metrics/includeProbabilisticMerges=false/windowStart=2021/windowEnd=2025/*.parquet" \
  --include "researcher_community/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "researcher_community/includeProbabilisticMerges=false/windowStart=2011/windowEnd=2015/*.parquet" \
  --include "researcher_community/includeProbabilisticMerges=false/windowStart=2016/windowEnd=2020/*.parquet" \
  --include "researcher_community/includeProbabilisticMerges=false/windowStart=2021/windowEnd=2025/*.parquet" \
  --include "researcher/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "authored/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "affiliated_with/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "work/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "published_in/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "has_topic/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "venue/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "topic/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "institution/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "resolves_to/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet" \
  --include "work_member/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/*.parquet"

# Only with --seed-metric bridge:
aws s3 sync \
  "s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export/primary-refined/researcher_bridge/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/" \
  "./phase6-round4/primary-refined/researcher_bridge/includeProbabilisticMerges=false/windowStart=1000/windowEnd=2027/" \
  --exclude "*" --include "*.parquet"
```

The export manifest is already in the repository at
`modules/spark/target/phase-06/stage-b/a01/round-4/export/export-manifest.json`.

**Running the preparation:**

```
sbt "storage/runMain scholarchain.storage.loader.NeptunePrepMain \
  --export-root ./phase6-round4 \
  --actual-export-uri s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export \
  --export-manifest modules/spark/target/phase-06/stage-b/a01/round-4/export/export-manifest.json \
  --out <out> --dataset-id <ids> --git-commit <40-hex commit>"
```

Then:

1. Review `load-report.json` (seeds, counts, mapping) and `rejected/rejected-records.jsonl`.
2. Upload **only** `<out>/nodes` and `<out>/edges` to `<load-source-uri>/run-<hex>/`.
3. From the bastion, start the load with `NeptuneLoaderRequest.cliArgs` and poll its status.

The sync, the upload, and a publish step that records the preparation through `LoadRecorder`
need a pipeline script, which storage cannot have (BLOCKED-ON infra-engineer).

## 13. Tests and bounded suites

- **`sbt storage/test`:** contract and unit suites on the fakes, DuckDB fixtures, and stub SDK
  clients (S3, DynamoDB, S3 Vectors, Neptune).
- **Bounded local load test (`BoundedLoadSuite`):**
  - 2,000 vectors (1,024 dimensions) in batches of 100, at most 20 PutVectors calls per second,
    then an idempotent replay;
  - 500 conditional DynamoDB writes, run twice;
  - the whole suite within 60 s, in-memory fakes only.
- **DynamoDB Local (`sbt storage/DockerTest/test`):** the conditional-write contract against
  DynamoDB Local. The build passes the pinned image as `-Dscholarchain.storage.dynamodbLocalImage`
  and the Ryuk image. The suites skip only when no Docker daemon is reachable; that check comes
  first in `DynamoDbLocalGuards`.
- **Bounded AWS integration suite (`sbt storage/It/test`, human only):**
  - run as
    `SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=<profile> SCHOLARCHAIN_CONFIG_FILE=<dev config> sbt storage/It/test`;
  - needs `scholarchain.aws.region`, `storage.s3.bucket`, `storage.dynamodb.tables.*` and
    `storage.s3-vectors.bucket`, from the config file or the declared `SCHOLARCHAIN_*` variables;
  - with `SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1` plus the tunnel, it also runs one read-only graph
    query;
  - the S3 Vectors test runs only with `SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX=<dedicated test
    index>` (preferred) or `SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1` (live index,
    explicit opt-in); otherwise it is skipped;
  - at most 10 items per store, keys tagged `it-<8 hex>`, and no resource created or deleted;
  - exact-item cleanup for DynamoDB and vectors only; S3 objects stay under
    `logs/storage-it/<runTag>/` until the 1-day lifecycle expiry;
  - **STS requirement.** A `role_arn` profile (with `source_profile` or `credential_source`),
    such as the integration profile, and web identity make the SDK default chain load
    `software.amazon.awssdk.services.sts.internal.StsProfileCredentialsProviderFactory` or
    `...StsWebIdentityCredentialsProviderFactory` by reflection. Those class names were read from
    `ProfileCredentialsUtils` and `WebIdentityCredentialsUtils` in SDK 2.57.8 and are pinned by
    `CredentialModulesSuite`. Without the `software.amazon.awssdk:sts` module the first request
    fails inside the SDK. The build puts `sts` on the storage runtime, Test and It class paths
    (build-engineer). `AwsIntegrationGuard.assumeEnabled` fails every test at once, before any
    client is built, with a message naming the artifact (`CredentialModules.checkSts`) when
    `AWS_PROFILE`, `AWS_WEB_IDENTITY_TOKEN_FILE` or `AWS_ROLE_ARN` is set and the classes are
    missing. It reads only whether those variables are set, never the AWS config or credentials
    files, so a set `AWS_PROFILE` always asks for STS. No loader entry point builds clients from
    a profile today. A future one should call the same check. It is not in
    `AwsClients.Settings.runtime`, because rag and services exclude STS by design.
- **SDK wire tests (`S3VectorsWireSuite`, in `sbt storage/test`):** the writer and adapter on the
  real `S3VectorsClient` over an in-process endpoint (`testkit.CannedS3VectorsHttp`), with
  documents built exactly like the integration suite's.

## 14. Infrastructure requirements for infra-engineer

This is a request, not Terraform. Every name below reaches the code through configuration.

**DynamoDB.** Use on-demand billing, encryption at rest, and point-in-time recovery on
RunLedger, EvidenceBundle and ArtifactRegistry.

| Table (config key) | Key schema (all `S`) | GSI (projection ALL; key attributes `S`) | TTL attribute |
| --- | --- | --- | --- |
| `run-ledger` | HASH `runId` | `stage-startedKey-index`: HASH `stage`, RANGE `startedKey` | - |
| `entity-link-cache` | HASH `mentionId` | `researcherId-index`: HASH `researcherId`, RANGE `mentionId` | - |
| `query-session` | HASH `sessionId`, RANGE `turnKey` | - | `expiresAt` |
| `evidence-bundle` | HASH `bundleId`, RANGE `recordKey` | - | - |
| `artifact-registry` | HASH `artifactName`, RANGE `runId` | `runId-index`: HASH `runId`, RANGE `artifactName`; `artifactName-runStartedKey-index`: HASH `artifactName`, RANGE `runStartedKey` | - |
| `researcher-metric-cache` | HASH `researcherId`, RANGE `windowKey` | - | - |

IAM on these tables:

- Runtime role: `GetItem` and `Query` on all six tables and their indexes; `PutItem` on
  QuerySession and EvidenceBundle.
- Loader role: `PutItem`, `GetItem`, `Query` and `BatchWriteItem` on all six.
- Neither role needs `DeleteItem`, `DeleteTable` or `CreateTable`.
- Integration role: `PutItem`, `GetItem` and `Query` on RunLedger and ArtifactRegistry (and their
  indexes), and `DeleteItem` on those two tables only, for exact-item cleanup. The suite writes no
  other table, so nothing else is missing.

**S3 Vectors.** One vector bucket (`storage.s3-vectors.bucket`), created after 2026-09-30, with
default index mode ENHANCED. Five indexes:

| Index | dataType | dimension | distance | mode | nonFilterableMetadataKeys |
| --- | --- | --- | --- | --- | --- |
| researcher-profile-v1, collaboration-community-v1, paper-abstract-v1, collaboration-path-v1, topic-institution-summary-v1 | float32 | 1024 | cosine | ENHANCED | textUri, textSha256, embeddingModelVersion, runId, entityId, chunkOrdinal, schemaVersion |

IAM:

- Runtime role: `s3vectors:QueryVectors`, `s3vectors:GetVectors`, `s3vectors:GetIndex`.
- Loader role: also `s3vectors:PutVectors`.
- Integration role: also `s3vectors:DeleteVectors` (exact keys only).

**S3.** The runtime-artifact bucket (`storage.s3.bucket`) with the six prefixes, plus
`curated/evidence-bundles/` for bundle overflow. The Phase 6 bucket is referenced only through
the `--actual-export-uri` argument and is read only by the human's sync.

- Lifecycle rules: expire `logs/storage-it/` after 1 day and `logs/` after 90 days. No durable
  record is written under `logs/` (section 3).
- Loader: `s3:GetObject`, `s3:PutObject` and `s3:ListBucket`. Uploads send
  `x-amz-checksum-sha256`; a bucket policy may require `if-none-match` on PutObject.
- Integration role: `s3:PutObject`, `s3:GetObject` and `s3:ListBucket` on `logs/storage-it/*`
  only. **No `s3:DeleteObject`**: the suite never deletes, and lifecycle expires its objects.
- Runtime: `s3:GetObject` on `semantic-context/*` and `curated/*`, and `s3:PutObject` on
  `curated/evidence-bundles/*` for oversized bundles.

**Neptune** (bounded, burst lifecycle):

- A bulk-load IAM role (`storage.neptune.bulk-load-role-arn`), associated with the cluster and
  trusted by `rds.amazonaws.com`, with `s3:GetObject` and `s3:ListBucket` on
  `storage.neptune.load-source-uri`
  (https://docs.aws.amazon.com/neptune/latest/userguide/bulk-load-tutorial-IAM.html).
- An S3 gateway VPC endpoint in the cluster's VPC route tables. There is no NAT, and the loader
  reads S3 through this endpoint
  (https://docs.aws.amazon.com/neptune/latest/userguide/bulk-load-tutorial-vpc.html).
- IAM database authentication on. Data-plane actions
  (https://docs.aws.amazon.com/neptune/latest/userguide/iam-dp-actions.html):
  - runtime principal: `neptune-db:ReadDataViaQuery` and `neptune-db:GetQueryStatus` only
    (optionally with `neptune-db:QueryLanguage = OpenCypher`);
  - load operator: `neptune-db:StartLoaderJob`, `neptune-db:GetLoaderJobStatus` and
    `neptune-db:ListLoaderJobs`;
  - no principal used by code gets `WriteDataViaQuery`, `DeleteDataViaQuery` or `ResetDatabase`.
- An EC2 bastion in the VPC; SSM Session Manager is preferred over an open SSH port. Its security
  group lets the bastion reach the cluster on 8182. The human tunnels
  `localhost:8182 -> <cluster endpoint>:8182` and maps the cluster host name to 127.0.0.1, so the
  TLS and SigV4 host checks hold.
- All of the above is security-relevant (IAM and network exposure) and needs human approval
  before apply.

## 15. Known issues and open items

- **KNOWN ISSUE:** the manifest `targetUri`, `supportingWorksUri` and `maximumTeamWorksUri` point
  at `.../phase-06/export`, while the files live under `.../stage-b/a01/round-4/export`. Handled
  by the explicit mapping in 4.3. A Phase 6 fix belongs to spark-engineer; storage does not edit
  Spark files.
- **CLOSED (first AWS integration run, S3 Vectors; root cause confirmed, fix in code, AWS
  re-run pending):** the first write of 3 fresh vectors returned `(failure = None, written = 0)`
  (`BoundedAwsIntegrationSuite`, the `first.written` assertion).
  - **Confirmed root cause (human's real AWS re-run of `sbt storage/It/test`):** PutVectors
    answered `ValidationException: Invalid record for key ...: Empty arrays are not allowed in
    metadata (fieldList: vectors[0].metadata)`. The codec sent `"topicIds": []` and
    `"institutionIds": []` for researchers with no topics or institutions (the integration
    documents, which are real-shaped and stay unchanged). This rule is not in the AWS
    documentation.
  - **Fix (Phase 7 follow-up, human-approved contract change):** a list key with no values is
    omitted (`VectorMetadataCodec.omitEmptyLists`), a missing list key decodes to the empty list,
    and an explicit stored `[]` is malformed (section 6). The fake and the in-process endpoint
    now refuse an empty array with the service's message and path, and `S3VectorsWireSuite`
    and `VectorSuite` show the write-and-replay path (3 written, 3 skipped) on both. The
    integration suite's inputs and assertions are unchanged. **Next step (human):** re-run
    `sbt storage/It/test` to confirm against AWS.
  - The entries below are the earlier analysis, kept for the record.
  - **Root cause in code:** the writer reported a wholesale store refusal of a small write as a
    clean zero (section 6, now fixed).
  - **What the code rules out:** the skip pre-check cannot produce it for fresh keys. Skipping
    needs stored metadata equal to the new metadata, and a missing key yields none under either
    GetVectors answer shape (section 6). Rejections before the put are ruled out too: the same
    run's S3 test proved HeadObject returns the SHA-256 checksum on that prefix, and the same
    documents pass every pre-check in `S3VectorsWireSuite`.
  - **What the evidence leaves:** the service refused each of the 3 vectors with HTTP 400
    `ValidationException`. Bisection made 5 PutVectors calls and recorded 3 rejections with the
    service's message. The integration assertion did not print the rejections, so the
    service's reason is not known yet.
  - **Was not verified, now confirmed:** the one request feature the integration documents have
    and no unit fixture had is empty ID lists (`"topicIds": []`, `"institutionIds": []`). The
    re-run confirmed that this is what the service refuses (above).
  - The re-run's message showed the service's reason and field list because of the earlier
    `validationMessage` and diagnostic-clue changes.
- **KNOWN, non-blocking (MINOR-4):** with `batchSize` 2 or 3 (every batch below
  `MinSystemicSplit` = 4), a systemic `ValidationException` that refuses every vector is bisected
  to single vectors in every batch (3 PutVectors calls for a batch of 2, 5 for a batch of 3), and
  `wholesaleRefusal` fires only after the last batch. The default `batchSize` of 100 is not affected: its first batch
  stops as systemic after a bounded bisection. No code change.
- **KNOWN, non-blocking (MINOR-5):** the STS class-path guard (`CredentialModules`) reads only
  environment variables. A `role_arn` in the `[default]` profile with `AWS_PROFILE` unset is not
  caught early; the SDK then fails on the first request with its own "sts module must be on the
  class path" error. The load fails, never skips. Documented in the `CredentialModules`
  scaladoc. No code change.
- The Neptune query texts (`GraphQueries`) have not run against a live cluster yet. The
  integration suite runs one read when a cluster exists.
- The DynamoDB Local run of the contract suite (UTF-8 ordering, sparse GSIs, condition
  expressions with leases) is pending a human run with Docker.
- The Phase 6 export root and the subset policy are command-line arguments. There is no core
  configuration key for them yet (BLOCKED-ON domain-engineer if one is wanted).

## 16. Embedding and S3 Vectors ingestion (Phase 8)

Module seam (orchestrator decision): storage owns the source extraction, the queue, the text
store, the `TextEmbedder` port and the driver; rag renders documents and implements the embedder
(Voyage). Everything rag calls is outside `scholarchain.storage.loader` (packages `ingest`,
`ports`, `vectors`, `fakes`), so `checkRuntimeIsolation` holds.

### 16.1 Profile-source extraction (`loader.ProfileSourceExtract`, `ProfileSourceMain`)

- Reads the local sync of the Round 4 export (section 10; primary role; tables
  `ProfileSourceExtract.Tables`). Provenance input URIs are the **actual** export root
  (`--actual-export-uri`), never the manifest `targetUri`.
- Slices: `subset` (the Neptune subset, read from the `nodes/researcher.csv` and `nodes/work.csv`
  `:ID` column of a `NeptunePrepMain` output directory, 1,417 researchers and 11,803 works in
  Phase 7) or `full`.
- Records (`ingest.ProfileSources`, codec `ProfileSourceCodec`, schema version 1):
  `researcher-facts` (one per `researcher_metrics` row: researcher x window),
  `community-facts` (communities of 2+ members per window), `work-facts` (baseline window, no
  abstract; `citationCount` is always `null` because the export has no citation table),
  `collaboration-path-facts` (benchmark pairs and hops per window), `topic-institution-facts`
  (baseline window; counts over the slice, `countScope`).
- Output: `semantic-context/profile-source/run-<hex>/<type>/part-<5 digits>.jsonl`, at most
  `--max-records-per-shard` (default 5,000) records each, plus `source-manifest.json`; rejected
  rows under `reports/storage-profile-source/run-<hex>/rejected-records.jsonl`; provenance through
  `LoadRecorder`.
- **Memory (full mode).** Rows are held in memory per table (as in section 10). `coauthor_edge` of
  four windows and `researcher` dominate; the full mode needs a heap of several GB and has not
  been run. Use `subset` unless a human sizes the machine first.

### 16.2 Queue, text store, driver

- Text store: `semantic-context/vector-text/<documentType>/<2 hex>/<64 hex>.txt`,
  content-addressed (`S3Layout.documentTextKey`), so immutable and shared by runs.
- Queue (`ingest.EmbeddingQueue`): no SQS (a new AWS resource). Bounded JSONL shards (default
  200, at most 5,000 documents) and an immutable `queue-manifest.json` under
  `semantic-context/embedding-queue/run-<queue hex>/`.
- Status cannot live in the manifest (the object store never overwrites). Each shard's attempts
  are immutable markers `attempts/run-<ingest hex>/<shard>/attempt-NN.{claim,failed,aborted,done}.json`
  and `exhausted.json`. A claim is written with `If-None-Match`; an existing claim stops the
  invocation as a conflict. Each invocation writes
  `reports/storage-vector-ingest/run-<ingest hex>/invocations/invocation-NNNN.json` listing every
  shard with its status, plus dead-letter files `dead-letter/<shard>.attempt-NN.rejected.jsonl`
  and `dead-letter/<shard>.exhausted.jsonl`.
- Driver (`ingest.VectorIngestionDriver`): skip before embedding when the stored metadata equals
  the new metadata apart from `runId`; re-embed on a model change or facet change; embed in
  batches bounded by `embedBatchSize` and the embedder's `maxBatchSize`/`maxBatchCharacters`;
  write each batch at once through `VectorBatchWriter` (`OnTextChange.Replace` by default).
  Failed attempts retry up to `maxAttemptsPerShard` (default 3) and then dead-letter the shard;
  an interrupted claim counts as failed; a fatal error (embedder `Fatal`, missing index, access
  denied) aborts without using the budget. Bump `retryGeneration` for a new run with a fresh
  budget (unchanged documents are skipped without an embedding call).
- Ledger: `started`, then `succeeded` with provenance (counters `written.<index>`,
  `skipped-unchanged`, `shard-retries`, `shard-failed-attempts`, ...) or `failed` with the counts
  in the reason. `RunLedgerEntry` itself has no count fields; counts live in the provenance and
  the snapshot. A crash leaves `started`; the next `begin` waits for the ledger lease (6 h by
  default).
- Run-level status: on success the driver writes `run-status.json` under the run's reports
  prefix (per shard status, documents, attempts and done attempt; sums of the `done` markers'
  counts; dead-letter URIs). It has no invocation ID, number, wall time or throughput, so it is
  the same bytes whichever invocation completes the run. The provenance `outputUris`, the
  `_manifest.json` and the `embedding-ingest/status` ArtifactRecord name `run-status.json`, never
  a per-invocation snapshot. So a run that failed after `_provenance.json` was written (the
  manifest, registry or ledger write failed) reaches `succeeded` when resumed: every S3 write is
  `Unchanged`, and the registry's create-once hash excludes `runStartedKey`. Different content
  under any of these keys is still a `Conflict` (`VectorIngestionResumeSuite`).
- Query latency: `vectors.QueryLatencySampler` (at most 200 queries, topK at most 100,
  optional rate limit; nearest-rank p50/p95/max).

### 16.3 Runtime port factory (`runtime.StoragePorts`)

- `StoragePorts.fromConfig(config, env, now)`, `fromScholarChain(cfg, env, now)` and
  `fromParts(aws, s3, tables, vectors, env, now)` return a closeable bundle of `objects`,
  `vectors`, `stores`, `recorder`, `layout` and `vectorsConfig`. rag and services get ports and
  never get SDK clients.
- `fromConfig` reads only the `aws`, `storage.s3`, `storage.dynamodb` and `storage.s3-vectors`
  sections. If any of them has a placeholder or an invalid value, the call is refused with every
  key listed, before any client is built.
- Credentials come from the SDK default chain, and the region comes from configuration. If the
  environment asks for a role (`AWS_PROFILE` or web identity) and the `sts` module is absent, the
  call is refused up front. rag and services do not ship `sts`, so they run on the runtime role.
- `close()` closes every client once and rethrows the first failure.
- `countVectors(index, maxPages = 100)` pages `ListVectors` with keys only, 1,000 per page. It is
  read-only and makes O(n / 1000) calls. At the page bound it reports `complete = false`, and the
  hard bound is 1,000 pages.
- `LoadRecorder.succeed` also writes `reports/<stage>/run-<hex>/_config.json`. It holds the
  literal configuration that was hashed into the run ID, including `embedding.renderer-version`.

### 16.4 Review fixes (code review, Phase 8)

- **Upstream accounting** (`EnqueueRequest`). New fields, each defaulting to the old behaviour:
  - `sourceRecordCount: Option[Long]`;
  - `upstreamRejections: Seq[UpstreamRejection(entityId, sourceType, reasons)]`;
  - `notMeaningful: Map[String, Long]`, keyed by `ProfileSourceType` wire name.
- What the provenance records:
  - input is the source records;
  - output is the queued documents;
  - rejected is the upstream refusals plus the enqueue refusals.
- Every line of `rejected-records.jsonl` carries `stage`: `render` or `enqueue`.
- Identities:
  - records: `sourceRecordCount = renderedRecords + upstreamRejections + notMeaningful`. This is
    checked before anything is written, and the request is refused if it does not hold.
  - documents: `renderedDocuments = queued + rejectedAtEnqueue + duplicatesCollapsed`. Conflicting
    duplicates are rejected one per copy, so every document counts once.
- **Attempt numbers.** Marker names are `attempt-NN`, with at least two digits. They are parsed at
  any width, so attempt 100 is read back. Aborted attempts are bounded by
  `maxAbortedAttemptsPerShard` (default 10). At the bound the invocation ends with a clear reason
  and claims nothing.
- **`ProfileSourceMain`.**
  - Unknown, repeated or malformed flags exit with code 2.
  - `--dry-run` accepts only `true` or `false`.
  - The default is a dry run, so a live run needs `--dry-run false`.

### 16.5 Bounded profile for the first live ingestion (human)

Neptune subset only; `writeRatePerSecond` 5 (default), `writeBatchSize` 100, `embedBatchSize`
64, `maxAttemptsPerShard` 3. A smoke run uses `maxShardsPerInvocation = 1`. Anything larger,
including full mode, is an expensive-scale change for the human.

## 17. Collaboration workflow ports (Phase 9)

Ports in `ports.collab` (`ResearcherDirectory`, `CommunityReader`, `MetricRanking`,
`QueryAuditStore`) and `ports.SecretSource`. Each has an in-memory fake (`fakes`) and an adapter.
One contract suite runs against the fake, the adapter over `InMemoryKvTable`, and the adapter over
`DynamoKvTable` with a stub SDK client (`collab.*ContractSuite`). The collaboration types are in a
sub-package so that a `ports.*` wildcard does not shadow rag's earlier placeholder types.

| Port | Adapter | Store | Read |
| --- | --- | --- | --- |
| `ResearcherDirectory` | `dynamodb.KvResearcherDirectory` | `ResearcherDirectory` (**proposed**) | one GSI Query (`normalizedName-researcherId-index` or `surname-researcherId-index`), limit at most 50, researcher ID order, eventually consistent; on the request path at most 4 pages under one deadline (section 17.1) |
| `CommunityReader` | `dynamodb.KvCommunityReader` | `CollaborationAggregates` (**proposed**), `COMMUNITY#<id>` / `W#<s>-<e>` | one GetItem |
| `MetricRanking` | `dynamodb.KvMetricRanking` | `CollaborationAggregates` `RANK#<field>` item (top 100) plus the existing `ResearcherMetricCache` | one GetItem plus at most 50 GetItem; a stale ranking is `Conflict`, a dangling entry `NotFound` |
| `QueryAuditStore` | `dynamodb.KvQueryAuditStore` | `QueryAudit` (spec only, Terraform in Phase 12) | create-once PutItem |
| `SecretSource` | `secretsmanager.SecretsManagerSecretSource` | Secrets Manager `GetSecretValue` | one call, no cache |

No existing store holds a researcher name index or community aggregates. Neptune holds
`displayName` and `communityId` only for the bounded subset and cannot match core's normalised
name. DynamoDB has no researcher name item. The export's `community` and `cross_community_edge`
tables are not loaded anywhere. The two proposed tables would need Terraform (infra-engineer)
and `storage.dynamodb.tables.*` keys (domain-engineer). Section 17.3 replaces them for the
current subset with an S3 snapshot read at startup, so no loader writes the proposed tables. The
DynamoDB adapters stay as an alternative, and `runtime.CollaborationStoragePorts` still takes
explicit table names. `QueryAudit` (a write) still needs its table (infra-engineer, Phase 12).

Timeouts (`AwsClients.Timeouts`, named constants because no configuration key exists): the batch
and loader clients have connect 5 s and socket 30 s on the url-connection client, and an API call
attempt timeout of 30 s and an API call timeout of 60 s, with `RetryPolicy.Default` (6 attempts).
These are unchanged and are not used on the request path.

### 17.1 Request-path bound

Every store the rag workflow reads or writes per request runs while an HTTP request waits. With
the batch values, one hung read could take about 6 x 30 s plus backoff (about 183 s), because a
socket timeout is an I/O failure and is retried. Every request-path build therefore takes its
bound from configuration, `scholarchain.storage.request-path` (core `RequestPathConfig`, read with
`RequestPathConfig.from(config)` or `StorageConfig.from(c).map(_.requestPath)`; keys and rules
are owned by domain-engineer):

| Key | Reference default | Used as |
| --- | --- | --- |
| `connect-timeout` | 3 s | url-connection connect timeout |
| `socket-timeout` | 10 s | url-connection socket (read) timeout |
| `attempt-timeout` | 10 s | SDK API call attempt timeout |
| `call-timeout` | 10 s | SDK API call timeout, and the budget's per-attempt allowance (SDK retries are off, so one SDK call is one attempt) |
| `max-attempts` | 2 | attempts per call |
| `total-budget` | 15 s | wall-clock budget of one call, attempts and backoff included |

- `AwsClients.requestPath(settings, rp)` sets the four client timeouts from `rp`, and the
  `*RequestPath` builders (`s3RequestPath`, `dynamoDbRequestPath`, `s3VectorsRequestPath`,
  `neptuneDataRequestPath`) and `secretsManager(settings, rp)` use it.
- `RetryPolicy.requestPath(rp)` has `max-attempts` attempts and a `RetryBudget(total-budget,
  call-timeout)`. Before a retry the policy checks that the time already spent, plus the backoff,
  plus `call-timeout` still fits in `total-budget`. If not, the call fails with
  `RetriesExhausted` without starting another attempt.
- The backoff is not configured: full jitter, at most `RetryPolicy.RequestPathBaseDelay` (100 ms)
  after the first attempt and `RequestPathMaxDelay` (200 ms) after later ones.
- With the reference defaults, a hung first attempt takes 10 s, and 10 + 0.1 + 10 > 15, so no
  second attempt starts. A call that fails fast is retried once. Worst case: 15 s.
- The budget cannot interrupt a running attempt; the SDK call timeout does that.

Request-path builders. All of them take a `RequestPathConfig`; nothing on the request path uses a
constant timeout.

| Store (rag `WorkflowStores` field) | Builder | Client |
| --- | --- | --- |
| directory, communities, ranking, audit (DynamoDB) | `CollaborationStoragePorts.fromParts(aws, tables, rp)` | `dynamoDbRequestPath` |
| directory, communities, ranking (snapshot, section 17.3) | `SnapshotCollaboration.load(objects, manifestKey)` over `RequestPathReads.objects(...)` | `s3RequestPath` |
| metrics (`ResearcherMetricCache`) | `RequestPathReads.metricCache(aws, tables, rp)` | `dynamoDbRequestPath` |
| entityLinks (`EntityLinkCache`) | `RequestPathReads.entityLinks(aws, tables, rp)` | `dynamoDbRequestPath` |
| objects (excerpts, runtime bucket) | `RequestPathReads.objects(aws, s3, rp)` | `s3RequestPath` |
| vectors (S3 Vectors query) | `RequestPathReads.vectorStore(aws, vectors, rp)` | `s3VectorsRequestPath` |
| graph (Neptune openCypher; refuses `read-only = false`) | `RequestPathReads.graphReader(aws, neptune, rp)` | `neptuneDataRequestPath` |
| secret source | `SecretsManagerSecretSource.runtime(aws, rp)` | `secretsManager(settings, rp)` |

Each `RequestPathReads` factory returns a `RequestPathPort[P]`, which holds the port and closes its
client once. rag and services wire these; this change does not touch them.

The batch, loader and ingest builds are unchanged. `StoragePorts`, which the Phase 8 vector ingest
writes through, keeps `RetryPolicy.Default`, and the batch clients (`AwsClients.s3`, `dynamoDb`,
`s3Vectors`, `neptuneData`) keep `AwsClients.Timeouts` (30 s / 60 s). The same holds for Neptune
loading, `Phase6Loads`, `ProfileSourceMain` and `CollaborationSnapshotMain`.

Per-port-call guarantee (fix round 3, minor 1; extended to every multi-request call in fix
round 4, major 5). Let `B` be `total-budget` (15 s by default).

Every request-path port call below finishes or fails within `B`, measured from the start of the
port call, every page, batch, sub-call and retry included. "One request" calls are bounded by the
request-path retry budget itself (`total-budget`, each attempt at most `call-timeout`). "Shared
deadline" calls start one `CallDeadline` of `B` and run every SDK request under it. Signatures
and port interfaces are unchanged.

| Port call (request-path build) | SDK requests per call | Bound | Page or batch cap |
| --- | --- | --- | --- |
| `ResearcherDirectory.exact`, `bySurname` (`KvResearcherDirectory`, `CollaborationStoragePorts`) | GSI Query pages | shared deadline | `DynamoKvTable.RequestPathMaxQueryPages` = 4 pages, else refused |
| `CommunityReader.community` (`KvCommunityReader`) | one GetItem | one request | none needed |
| `MetricRanking.top` (`KvMetricRanking`) | 1 + at most 50 GetItem | shared deadline | 51 reads (`limit <= 50`) |
| `QueryAuditStore.put` (`KvQueryAuditStore`) | PutItem, plus one GetItem after a refused condition | shared deadline | 2 requests |
| `EntityLinkCacheStore.byResearcher` (`RequestPathReads.entityLinks`) | GSI Query pages | shared deadline | 4 pages, else refused |
| `EntityLinkCacheStore.get` | one GetItem | one request | none needed |
| `EntityLinkCacheStore.put` | PutItem, plus one GetItem after a refused condition | shared deadline | 2 requests |
| `EntityLinkCacheStore.putAll` | (loader operation, BatchWriteItem chunks) | refused at once with `Unsupported(EntityLinkCacheStore.PutAllRefused)` | 0 requests |
| `ResearcherMetricCacheStore.get` (`RequestPathReads.metricCache`) | one GetItem | one request | none needed |
| `ResearcherMetricCacheStore.allWindows` | Query pages | shared deadline | 4 pages, else refused |
| `ResearcherMetricCacheStore.put` | PutItem, plus one GetItem after a refused condition | shared deadline | 2 requests |
| `VectorStore.query` (`S3VectorStore`, `RequestPathReads.vectorStore`) | QueryVectors pages (`nextToken`) | shared deadline | `S3VectorStore.queryPageCap(topK)` = `topK / 100 + 2` pages (2 for rag's `topK <= 30`), else refused |
| `VectorStore.get` | GetVectors batches of 100 keys | shared deadline | `S3VectorStore.RequestPathMaxGetBatches` = 10 batches (1,000 keys); more keys are refused before any request |
| `VectorStore.put`, `describe` | one PutVectors (at most 500 vectors), one GetIndex | one request | none needed |
| `ObjectStore.get`, `head` (`S3ObjectStore`, `RequestPathReads.objects`) | one GetObject, one HeadObject | one request | none needed |
| `ObjectStore.getAtMost(key, maxBytes)` (phase 9 fix round 5) | one ranged GetObject (`Range: bytes=0-<maxBytes>`), body read inside the SDK call | shared deadline (one request; its `apiCallTimeout` is at most the time left) | at most `maxBytes + 1` bytes held; more is the fixed `ObjectStore.tooLarge(maxBytes)` |
| `ObjectStore.putImmutable` | PutObject, plus one HeadObject after a 412 | shared deadline | 2 requests |
| `ObjectStore.list` | ListObjectsV2 pages | shared deadline | `S3ObjectStore.RequestPathMaxListPages` = 10 pages (10,000 keys), else refused |
| `GraphReader.read` (`NeptuneGraphReader`, `RequestPathReads.graphReader`) | one ExecuteOpenCypherQuery | one request | none needed |
| `SecretSource.secretString` (`SecretsManagerSecretSource.runtime`) | one GetSecretValue | one request | none needed |
| directory, communities, ranking over the snapshot (`SnapshotCollaboration`) | none per request (in memory) | no I/O | none needed |
| `SnapshotCollaboration.load` (startup, not per request) | manifest and part HeadObject and GetObject | not a per-request call and not bounded by one `B` as a whole; each read is one request bounded by the budget, and `SnapshotLimits` allows at most 64 parts | at most 2 + 2 x 64 requests |

Size-capped object reads (phase 9 fix round 5, m1). `ObjectStore.getAtMost(key: String,
maxBytes: Long): Either[StorageError, Option[Array[Byte]]]` is the read rag uses for request-path
excerpts. It returns the bytes when the object holds at most `maxBytes` bytes, `Right(None)` when
it is absent (404), and the empty array for an empty object (S3 answers 416 to a range on it).
An object larger than `maxBytes` is always the fixed error `ObjectStore.tooLarge(maxBytes)` =
`StorageError.TooLarge("s3", ObjectStore.GetAtMostOp, maxBytes + 1, maxBytes)`, with
`GetAtMostOp = "s3:GetObject (size-capped)"`: no key, no object bytes, and `bytes` is the lower
bound `maxBytes + 1`, not the object size. `maxBytes <= 0` or above
`ObjectStore.MaxGetAtMostBytes` is refused before any request with
`Unsupported` (`ObjectStore.badCap`). `S3ObjectStore` reads the body through a response
transformer that stops after `maxBytes + 1` bytes and aborts the stream, so the bound holds even if
a server ignored the range. `InMemoryObjectStore` overrides it without copying an over-cap object;
the trait default (wrappers, test doubles) checks `head` first and the length after `get`, and
relies on write-once keys. Tests: `s3/GetAtMostSuite`.

`S3VectorStore.countVectors` is not on the `VectorStore` port, so a request-path build does not
expose it. A request-path build of `EvidenceBundleStore`, `QuerySessionStore`, `RunLedgerStore`
or `ArtifactRegistryStore` does not exist.

Caps and truncation. A shared-deadline call that would need a page or batch beyond its cap is
refused with `Unsupported("<api> <logical store>: more than <cap> pages or batches in one
request-path call")` (`CallDeadline.capExceeded`, fixed text). It never returns a silently
truncated result. No port contract here allows truncation: `KeyValueTable.query` promises "at
most `limit`" items, not fewer while more remain. The only existing truncation, the unbounded
`S3VectorStore.query` stopping at `topK / 100 + 2` pages, is kept unchanged on the batch path.
The DynamoDB page cap of 4 is far above need: a Query page ends at `Limit` items or 1 MB, and the
request-path limits (50 directory entries, rag's 25 entity links, 100 metric windows, all a few
KB at most) fit in one page.

- How it works:
  - `CollaborationStoragePorts.fromClient` passes `CallBound.of(RetryPolicy.requestPath(rp))`,
    which is `B` on the policy's clock, to the directory, ranking and audit adapters.
    `RequestPathReads` passes the same bound to `S3VectorStore`, `S3ObjectStore`,
    `EntityLinkCacheStore` and `ResearcherMetricCacheStore`.
  - Each port call starts one `CallDeadline`, and every SDK request of the call shares it. They
    use `KeyValueTable.get(key, deadline)`, `put(item, condition, deadline)`,
    `query(..., order, deadline)` and `queryIndex(..., order, deadline)`, and
    `ResearcherMetricCacheStore.get(r, w, deadline)`. The S3 and S3 Vectors adapters use
    `CallDeadline.runSdk` directly.
  - Before each page or batch the deadline is checked. A page, batch or sub-call is not started
    once the deadline has passed.
  - `RetryPolicy.within(deadline)` sets the sub-call's retry budget to the time left. The
    per-attempt allowance becomes the smaller of `call-timeout` and the time left, so a retry
    starts only if it can end before the deadline.
  - Every attempt of a shared-deadline call (DynamoDB, S3 and S3 Vectors) carries a
    request-level `apiCallTimeout` (`CallDeadline.attemptOverride`). It is
    `min(call-timeout, time left)` when the attempt starts, at least 1 ms, and it never exceeds
    the client's own value.
  - A sub-call that is refused, or that fails at or after the deadline, returns
    `RetriesExhausted(<api> [<logical table>], attempts, "per-call deadline exceeded")`, for
    example `dynamodb:Query ResearcherDirectory/surname-researcherId-index`,
    `s3vectors:QueryVectors`, `s3vectors:GetVectors`, `s3:PutObject`, `s3:HeadObject` or
    `s3:ListObjectsV2`. The text is fixed and names no key, prefix, index name, value or SDK
    message.
  - A refused create-once condition is always a `Conflict`. If the explaining read cannot run or
    finish inside the deadline, its reason is the fixed `DynamoKvTable.ConflictUnread`. rag then
    still reports a reused requestId. A PutItem that fails at the deadline is an error, never a
    success.
  - The in-memory fake uses the trait's default bounded `get`, `put`, `query` and `queryIndex`.
    They refuse a sub-call after the deadline and map a late service failure to the same error.
- Remaining in-flight overrun. The bound assumes the SDK honours the request-level
  `apiCallTimeout`. Each started attempt is given at most the time left, so the residual overrun
  is one started attempt's SDK cancel latency: the time between the SDK timer firing and the
  blocked call returning. That latency is not measured here; it needs the live smoke. A stub that
  ignores the timeout (`SlowDynamoDb(honourOverride = false)`, `SlowCalls(honourOverride =
  false)`) shows the worst case without that assumption: `B + call-timeout` (one attempt started
  just before the deadline runs to its full `call-timeout`). No page, batch or sub-call starts
  after the deadline in either case.
- A sub-call that succeeds after the deadline (only possible within that latency) keeps its
  result. A write that happened is never reported as failed. A page that succeeds after the
  deadline does not lead to another page: the call fails with the fixed error.
- Without a bound (batch and loader paths, `RetryPolicy.NoRetry`, local fakes built directly),
  `CallBound.of` is `None` and behaviour is unchanged: no request-level override, no page or
  batch cap, one retry run per SDK request.

Every request-path port call is covered; there is no "not covered" list any more. A failing
request ends the port call at once, because the adapters short-circuit on the first error.

Tests run on a virtual clock and check `RetriesExhausted`, at most `max-attempts` calls, and
elapsed time within `total-budget`, for both the reference defaults and a non-default
configuration:

- `RetryPolicySuite`: the policy itself, and that `Default` has no budget.
- `ClientTimeoutsSuite`: every request-path client carries the configured timeouts.
- `RequestPathReadsSuite`: hanging clients for vectors, graph, metric cache, entity links and
  objects (get and head). The runtime builds and the public factories carry the values read from
  a non-default `request-path` section. `StoragePorts` and the batch clients still use `Default`
  and the batch timeouts.
- `CollaborationAdapterSuite` ("F4: ..."): every DynamoDB collaboration port over
  `testkit.HangingDynamoDb`.
- `PerCallBoundSuite`: the per-port-call bound, over `testkit.SlowDynamoDb` (slow but successful
  DynamoDB) and a delaying in-memory table. It covers:
  - `ranking.top` with 50 slow GetItems ending within `B`, with none started after the deadline;
  - the ignored-timeout worst case;
  - the audit conflict read with a slow GetItem, and `B` used up by the PutItem;
  - a PutItem slower than `B`;
  - the unchanged normal paths;
  - `RetryPolicy.within`.
- `PagedCallBoundSuite` (fix round 4): every paged or batched request-path call, over
  `testkit.SlowDynamoDb` with `StubDynamoDb.queryPageSize` (paged Query), `testkit.SlowS3Vectors`
  and `testkit.SlowS3` (both on `testkit.SlowCalls`). For `directory.exact`, `directory.bySurname`,
  `entityLinks.byResearcher`, `vectors.query` and `vectors.get` it checks that many slow pages or
  batches fail within `B` with the fixed error, that no page or batch starts at or after `B`
  (also with a stub that ignores the timeout), that each request-level timeout is within
  `call-timeout` and the time left, that the cap is refused with the fixed error, and that the
  normal path is unchanged. It also covers `metricCache.allWindows`, `entityLinks.put` and the
  `putAll` refusal, `objects.list` and `objects.putImmutable`, and that unbounded builds carry no
  override.
- `SecretsManagerSecretSourceContractSuite`: the secret lookup.
- `SnapshotLoadSuite`: a snapshot load through a hanging request-path object store.

### 17.2 Secret source errors

No `StorageError` from a `SecretSource` (fake or adapter) holds the secret ID, the secret value or
SDK message text, because the SDK message can name the secret. A missing secret is
`NotFound("secretsmanager", "<redacted>")`. Every SDK failure, whether non-retryable
(`ServiceFailure`) or exhausted (`RetriesExhausted`), carries the fixed operation
`secretsmanager:GetSecretValue` and the exception class name only (`RetryPolicy.classOnly`).
Binary-only and empty secrets are `InvalidRecord` with fixed reasons. The contract tests check
not-found, access-denied, throttled-then-exhausted and malformed responses (unmarshalling failure,
binary-only, empty) with a key-shaped secret ID (`sk-ant-api03-AAAA_bbbb-CCCC`) and a marker in
every stubbed SDK message.

### 17.3 Collaboration snapshot (replaces the proposed ResearcherDirectory and CollaborationAggregates tables)

**Why not an existing store.**

- No existing store serves the directory or the aggregates as they are (analysis in the Phase 9
  storage report):
  - DynamoDB holds no names and has no index by metric value.
  - The S3 profile source lacks `anchorSource`, `anchorKey`, `mentionCount`, `workCount`,
    community neighbours and the full `ResearcherMetricItem`.
  - Neptune lacks `anchorKey` and per-window communities, cannot apply core's name
    normalisation, and is not running (destroyed after the Phase 7 burst).
- The Phase 6 export has every field, but it is Parquet, and the runtime cannot read Parquet:
  DuckDB is loader-only (`checkRuntimeIsolation`).

**Why a snapshot instead of new tables.** One derived artifact, read at startup, needs fewer live
steps than two new tables:

- Snapshot: (1) a local sync of two more export tables, and (2) one human run of
  `CollaborationSnapshotMain`.
- Tables: Terraform, IAM, a human apply, and a loader run.

**Producer.** `loader.CollaborationSnapshotExtract` and `CollaborationSnapshotMain` run offline.
They use the same `ParquetExportReader`, slice, `LoadRecorder` and idempotency as
`ProfileSourceMain`.

- Input: the primary role of the Round 4 export, tables `researcher` and `institution`
  (baseline), and `researcher_metrics`, `researcher_community`, `community` and
  `cross_community_edge` (the four windows).
- Slice: the researchers of the Neptune subset (the `:ID` column of a `NeptunePrepMain` output's
  `nodes/researcher.csv`).
- Records:
  - `directory-entry`: one per slice researcher. Institution names follow `institutionIds` order.
    A row without `anchorKey`, `anchorSource` or an institution name is rejected.
  - `community`: one per (communityId, window) pair that a slice researcher belongs to.
    Community IDs are window-local labels, so a label is never matched across windows.
    `crossCommunityEdgeCount` is the number of `cross_community_edge` rows touching the community
    in that window. `neighbours` holds the top 100 by count, then ID.
  - `researcher-metric`: `Phase6Builders.metric`, the same builder as the ResearcherMetricCache
    load, so evidence pointers are mapped and checked the same way.
- Output: `semantic-context/collaboration-snapshot/run-<hex>/<kind>/part-NNNNN.jsonl` plus
  `snapshot-manifest.json` (parts with record count, bytes and SHA-256, plus counts, slice,
  windows, export run, git commit).
- Rejections go to `reports/storage-collaboration-snapshot/run-<hex>/rejected-records.jsonl`,
  and provenance goes through the run ledger.
- Every object is immutable, a succeeded run is not repeated, and nothing is deleted.

**Sync before running.** `community` and `cross_community_edge` are not in the section 12 sync
list. Add one `--include` line per table and window to the sync command, in the section 12 form
`<table>/includeProbabilisticMerges=false/windowStart=<s>/windowEnd=<e>/` followed by the Parquet
file pattern. That is eight lines: `community` and `cross_community_edge`, each for `1000-2027`,
`2011-2015`, `2016-2020` and `2021-2025`.

**Runtime.** `snapshot.SnapshotCollaboration.load(objects, manifestKey, limits)` reads the
manifest and every part once, at startup. Pass an object store built with
`RequestPathReads.objects(aws, s3, requestPath, env)`, so each read is bounded by section 17.1.

- Each part must:
  - live under the manifest's own run prefix;
  - match the manifest's byte size and SHA-256;
  - decode strictly, line by line;
  - pass the port record's `validate`.
- Record counts must equal the manifest's, and duplicates are refused.
- Bounds (`SnapshotLimits.Default`): at most 64 parts, 16 MiB per part, 64 MiB in total and
  250,000 records.
- Sizes are checked before download. The manifest's stored size (`ObjectStore.head`, that is
  S3 HeadObject) must be within the part bound before it is read. Then every part is checked with
  `head`, all before any part is read: the stored size must be within the part bound, must keep
  the running total within the total bound, and must equal the manifest's `bytes`. A wrong key or
  a manifest that lies about sizes is refused without downloading the object. The
  after-download size and SHA-256 checks stay, and they catch an object replaced between `head`
  and `get` (only possible out of band, since snapshot keys are written once). HeadObject needs
  the same `s3:GetObject` permission as the read; for a missing key without `s3:ListBucket`, S3
  answers 403, which refuses the load as `MissingOrForbidden`.
- Any failure refuses the whole snapshot.
- The loaded value implements `ResearcherDirectory`, `CommunityReader` and `MetricRanking`, with
  the same normalisation, bounds and ordering as the DynamoDB adapters (the shared
  `CollaborationContract`). It does no I/O per request.

**Open items.**

- **No configuration key names the manifest yet**, so the caller passes `manifestKey`.
  domain-engineer: a key such as `storage.collaboration-snapshot.manifest-key`.
- **The runtime role must be able to read
  `semantic-context/collaboration-snapshot/run-*/`.** infra-engineer should check the IAM policy;
  no Terraform is authored here.
- **The snapshot is a point-in-time copy of one export run.** Its `sourceRunId` and manifest name
  that run. A new export needs a new snapshot run and a new manifest key.

Tests:

- `SnapshotCollaborationContractSuite`: the port contract, end to end through the parts and the
  manifest.
- `SnapshotLoadSuite`: refusals, bounds, and a bounded load over a hanging request-path object
  store.
- `CollaborationSnapshotExtractSuite`: real Parquet fixtures, rejections, bounded parts,
  idempotent re-runs, provenance and the strict CLI.
