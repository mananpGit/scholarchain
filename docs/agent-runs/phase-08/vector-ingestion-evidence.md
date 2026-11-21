# Phase 8 vector ingestion evidence (human-run)

The human ran these steps from docs/operations/phase-08-vector-ingestion-runbook.md, using sbt, the AWS CLI and Voyage. This file leaves out account IDs, ARNs, endpoints, IP addresses and keys. Bucket names are replaced with
<RUNTIME_BUCKET> and <VECTOR_BUCKET>. The raw reports are kept outside the repo, in ~/scholarchain-data/rag-reports/. Listing times in the raw CLI output are left out.

Every line has one of these labels:
- REAL-AWS: from a held report file of a live run.
- REAL-AWS (human-provided): from cli-crosscheck.txt or s3-evidence.txt, read-only CLI output that the human ran.
- REAL-AWS (human-reported): stated by the human; no held file shows it.
- LOCAL/FIXTURE: no AWS or Voyage call.

## Report files (E9)
- ingest-dry-run.json: SemanticIngestMain dry run, provider dry-run-deterministic, in-memory stores. LOCAL/FIXTURE.
- ingest-smoke.json: live one-shard smoke (invocation-0001 of the live ingest run). REAL-AWS.
- ingest-full-3.json: the live invocation that completed the run (snapshot invocation-0002). REAL-AWS.
- ingest-rerun.json: live re-run of the identical command after the run had succeeded. REAL-AWS.
- smoke.json: SemanticSmokeMain, retrieval smoke and latency. REAL-AWS.
- cli-crosscheck.txt: read-only list-vectors counts, two get-vectors samples and their texts, run with a non-loader profile. REAL-AWS (human-provided).
- s3-evidence.txt: read-only shasum of the two fetched texts; aws s3 ls --summarize for six prefixes; listing and contents of the embedding-render and storage-vector-ingest _provenance.json and _config.json. REAL-AWS (human-provided).
- There is no held report file for:
  - the step 1 profile-source extraction (stdout);
  - the full-ingest invocation that stopped when the credentials expired. Its failure writes also failed.

## Run identity (E11)
- Git commit: e8fdbfbd94c41b45349381bf0af1e775a091ba41.
  - The human reports this as the value passed as --git-commit on the live runs. REAL-AWS (human-reported).
  - The same value is the gitCommit in the embedding-render and storage-vector-ingest _provenance.json. REAL-AWS (human-provided).
- Profile source (REAL-AWS):
  - runId run:f2405a0b32425518a01f6377661e467c
  - manifestSha256 sha256:bab7031bf80881d75324fa60a1e97ab5fed3e375b2947d64657b4235d2745560
  - slice subset:neptune-subset, with 1,417 researchers and 11,803 works
- Queue (embedding-render run), REAL-AWS:
  - queueRunId run:d3deee7f542c5d999d8904c85948d9cc, 88 shards, maxDocumentsPerShard 200;
  - configHash sha256:222b401f61bf290a42cc5e81de7e5d0864f526758b91b31ec2c7539fff1ceb55 (human-provided).
- Live ingest run, REAL-AWS:
  - ingestRunId run:3419d8923ecaedfe3890e62a9b450ef1, the same in every live invocation;
  - configHash sha256:5b52c33718f79e5acce437e7b619f1906b59ed38362e5ce504018cf04d5ae1d1 (human-provided).
- Dry-run ingest run: ingestRunId run:2f9fc0f4bddb59ee0e813638bb5fc1cb (a different config, so a different run ID). LOCAL/FIXTURE.
- Ledger status by invocation, in run order:
  1. One-shard smoke: ingest.ledgerStatus failed and complete false. REAL-AWS. This is the expected pause. The failure text is:
     "ingest not complete: done 1/88 shards, dead-lettered 0, pending 87; this invocation: written 200, skippedUnchanged 0, rejected 0, failedAttempts 0, retries 0; status
     s3://<RUNTIME_BUCKET>/reports/storage-vector-ingest/run-3419d8923ecaedfe3890e62a9b450ef1/invocations/invocation-0001.json"
  2. First full invocation: stopped partway when the exported AWS credentials expired. REAL-AWS (human-reported).
     - The failure could not be recorded, so the RunLedger entry stayed started.
     - A re-run was refused with a Conflict on that run ID until the 6-hour lease expired.
     - No ledger item was edited or deleted.
  3. The identical command, re-run after the lease expired with a new --report-out: ingest.ledgerStatus succeeded, complete true and failure null. REAL-AWS.
  4. Re-run after success: ledgerStatus succeeded, alreadySucceeded true. REAL-AWS.

## Rejected records (E2a, E2b, E2c)
- E2a, step 1 live run: 17,429 source records, rejected 0, ledger succeeded. REAL-AWS (human-reported).
  - The prefix reports/storage-profile-source/run-f2405a0b32425518a01f6377661e467c/ holds 3 objects, 6,955 bytes. REAL-AWS (human-provided).
  - Missing from s3-evidence.txt: an object listing of that prefix and the contents of its _provenance.json. So the file does not show whether a rejected-records.jsonl exists, or what the profile-source provenance counters are.
- E2b, embedding-render _provenance.json (s3-evidence.txt). REAL-AWS (human-provided):
  - stage embedding-render, schemaVersion 2;
  - inputRecordCount 17,429, outputRecordCount 17,429, rejectedRecordCount 0, rejectedRecordUris empty.
  - Counters:

| Counter | Value |
| --- | --- |
| source-records.input | 17,429 |
| source-records.rendered | 17,429 |
| source-records.rejected-upstream | 0 |
| source-records.not-meaningful | 0 |
| source-records.not-meaningful.researcher-facts | 0 |
| source-records.not-meaningful.community-facts | 0 |
| source-records.not-meaningful.work-facts | 0 |
| source-records.not-meaningful.collaboration-path-facts | 0 |
| source-records.not-meaningful.topic-institution-facts | 0 |
| documents.input | 17,429 |
| documents.queued | 17,429 |
| documents.rejected-at-enqueue | 0 |
| documents.duplicates-collapsed | 0 |
| documents.queued.researcher-profile | 3,982 |
| documents.queued.collaboration-community | 1,436 |
| documents.queued.paper-abstract | 11,803 |
| documents.queued.collaboration-path | 20 |
| documents.queued.topic-institution-summary | 188 |
| shards | 88 |

  - The identity source-records.input = rendered + rejected-upstream + not-meaningful holds: 17,429 = 17,429 + 0 + 0.
  - The provenance has no rejected.* counter.
  - Rejected-records file: the embedding-render prefix lists only _config.json, _manifest.json and _provenance.json, so it holds no rejected-records.jsonl. There are therefore no lines to count by stage.
- E2c, report fields:
  - REAL-AWS, from ingest-smoke.json and ingest-full-3.json:
    - queue.rejected 0 and queue.rejectedUri null;
    - ingest.rejected 0, and every ingest.perIndex[].rejected 0;
    - units.perIndex[].refused 0 and notMeaningful 0 for all five types;
    - units.refusalSamples empty.
  - LOCAL/FIXTURE: ingest-dry-run.json shows the same zeros.
- Units by type (identical in all four ingest reports; REAL-AWS for the live reports):

| Source type | Index | sourceRecords | renderedRecords | units |
| --- | --- | --- | --- | --- |
| researcher-facts | researcher-profile-v1 | 3,982 | 3,982 | 3,982 |
| community-facts | collaboration-community-v1 | 1,436 | 1,436 | 1,436 |
| work-facts | paper-abstract-v1 | 11,803 | 11,803 | 11,803 |
| collaboration-path-facts | collaboration-path-v1 | 20 | 20 | 20 |
| topic-institution-facts | topic-institution-summary-v1 | 188 | 188 | 188 |
| Total | | 17,429 | 17,429 | 17,429 |

- units.minimumUnits is 10000, units.belowMinimumAllowed is false, and totalUnits 17,429 is at least 10,000. REAL-AWS.

## Throughput (E1)
- Whole run, from the storage-vector-ingest _provenance.json counters. REAL-AWS (human-provided):
  - documents, embedded and written 17,429; embed-calls 350; skipped-unchanged 0;
  - shards 88, shard-attempts 89, shard-failed-attempts 1, shard-retries 1;
  - replaced 0, metadata-updated 0, reembedded-for-metadata 0, rejected 0, duplicates-collapsed 0.
  - The provenance holds no elapsed time for the whole run.
- One-shard smoke (ingest-smoke.json), REAL-AWS:
  - shardsAttempted 1; documents, embedded and written 200; embedCalls 4; all 200 written to collaboration-community-v1;
  - elapsedSeconds 36.890808583, documentsPerSecond 5.421404617630524.
- Completing invocation (ingest-full-3.json), REAL-AWS:
  - shardsAttempted 33; documents, embedded and written 6,429; embedCalls 129;
  - elapsedSeconds 1213.573321334, documentsPerSecond and vectorsPerSecond 5.297578553336217;
  - retries 0, failedAttempts 1. The report does not name the shard or give the cause;
  - shards: total 88, done 88, pending 0, deadLettered 0;
  - written by index: paper-abstract-v1 2,259, researcher-profile-v1 3,982, topic-institution-summary-v1 188. It wrote nothing to collaboration-community-v1 or collaboration-path-v1.
- Invocation that stopped when the credentials expired. There is no report, so only arithmetic from the held files is possible:
  - run written 17,429 − 200 − 6,429 = 10,800 written;
  - run embed-calls 350 − 4 − 129 = 217 embed calls;
  - its elapsed time is unknown.
- Dry run, LOCAL/FIXTURE, not a measurement of AWS: 17,429 documents, 350 embed calls, elapsedSeconds 2.881524375.

## Duplicate handling (E3)
- queue.duplicatesCollapsed 0 and queue.rejected 0. REAL-AWS.
- The embedding-render counter documents.duplicates-collapsed is 0. REAL-AWS (human-provided).
- ingest.duplicatesCollapsed 0 in ingest-smoke.json, ingest-full-3.json and ingest-rerun.json. REAL-AWS. The run-level duplicates-collapsed counter is also 0. REAL-AWS (human-provided).
- replaced 0 and metadataUpdated 0, so no E3 stop trigger fired:
  - overall and in every perIndex entry, in ingest-smoke.json and ingest-full-3.json. REAL-AWS.
  - The run-level counters replaced 0, metadata-updated 0 and reembedded-for-metadata 0. REAL-AWS (human-provided).
- Run-level skipped-unchanged is 0, and ingest-full-3.json also has skippedUnchanged 0. REAL-AWS.
- Re-run (ingest-rerun.json), REAL-AWS:
  - alreadySucceeded true;
  - shardsAttempted 0, documents 0, embedded 0, embedCalls 0, written 0, skippedUnchanged 0;
  - replaced 0, metadataUpdated 0; perIndex empty; elapsedSeconds 0.
- What this shows: idempotency at the run level only. The succeeded run was recognised and nothing was read, embedded or written.
- What it does not show: document-level skip-unchanged (text hash plus model version). That was not exercised live. Its coverage is LOCAL/FIXTURE only (see final-report.md).

## Query latency (E4)
smoke.json, 20 queries per index, topK 10, unfiltered. REAL-AWS.

| Index | queries | succeeded | errors | p50 ms | p95 ms | max ms | meanHits |
| --- | --- | --- | --- | --- | --- | --- | --- |
| collaboration-community-v1 | 20 | 20 | 0 | 100.092625 | 150.511708 | 163.493583 | 10 |
| researcher-profile-v1 | 20 | 20 | 0 | 101.106667 | 216.402958 | 236.991958 | 10 |
| topic-institution-summary-v1 | 20 | 20 | 0 | 100.493833 | 146.215292 | 185.32625 | 10 |

- latencyErrors is empty. REAL-AWS.
- paper-abstract-v1 and collaboration-path-v1 were not latency-sampled.

## Index counts (E5)
- Smoke indexCounts, REAL-AWS:
  - all five entries failed with ServiceFailure(s3vectors:ListVectors <index>, AccessDeniedException ...) for the loader role (principal ARN redacted);
  - counted null, complete false, lowerBoundOnly false;
  - indexCountsComplete false.
- Counts compared, all REAL-AWS:
  - CLI count: read-only list-vectors with a non-loader profile (cli-crosscheck.txt; human-provided).
  - Run written: the storage-vector-ingest _provenance.json written.<index> counter (human-provided).
  - units.perIndex[].units: from the ingest reports.

| Index | CLI count | Run written | units.perIndex[].units |
| --- | --- | --- | --- |
| researcher-profile-v1 | 3,982 | 3,982 | 3,982 |
| collaboration-community-v1 | 1,436 | 1,436 | 1,436 |
| paper-abstract-v1 | 11,803 | 11,803 | 11,803 |
| collaboration-path-v1 | 20 | 20 | 20 |
| topic-institution-summary-v1 | 188 | 188 | 188 |
| Total | 17,429 | 17,429 | 17,429 |

- Each CLI count equals the run's written count plus skipped-unchanged, since skipped-unchanged is 0. No complete count is lower than the written totals, so that stop trigger did not fire.
- Pagination: the human confirmed from the CLI help that list-vectors has --max-items, --page-size and --starting-token. REAL-AWS (human-reported).

## Metadata schema (E6a, E6b) and text integrity (E6c)
- E6a, declared VectorMetadata fields (modules/core/src/main/scala/scholarchain/core/model/StoreRecords.scala). LOCAL/FIXTURE:
  schemaVersion, documentType, entityId, chunkOrdinal, researcherId, windowStart, windowEnd, sourceDataset, topicIds, institutionIds, communityId, embeddingModelVersion, textSha256, runId, textUri.
- E6b, stored metadata, one get-vectors --return-metadata sample each (cli-crosscheck.txt). REAL-AWS (human-provided):
  - paper-abstract-v1:
    - fields: textSha256, sourceDataset, entityId (work:a1d476fe564682804ac06e92aa5ac3b4), windowStart 1000, windowEnd 2027, documentType paper-abstract, schemaVersion 1, chunkOrdinal 0, textUri, runId;
    - embeddingModelVersion voyage:voyage-4-lite:1024;
    - runId run:3419d8923ecaedfe3890e62a9b450ef1;
    - sourceDataset crossref+dblp+openalex+opencitations+ror.
  - collaboration-path-v1:
    - the same set of fields; entityId X3 (the pair ID); documentType collaboration-path; windowStart 1000, windowEnd 2027;
    - embeddingModelVersion voyage:voyage-4-lite:1024;
    - the same runId.
  - Neither sample stores researcherId, topicIds, institutionIds or communityId.
  - The other three indexes were not spot-checked.
- E6c, text integrity: shasum -a 256 of the fetched text (s3-evidence.txt) compared with the stored textSha256 (cli-crosscheck.txt). REAL-AWS (human-provided).

| Index | textUri | Stored textSha256 | sha256: + fetched-text shasum | Match |
| --- | --- | --- | --- | --- |
| paper-abstract-v1 | s3://<RUNTIME_BUCKET>/semantic-context/vector-text/paper-abstract/e6/e695098b6e600edcc3154bfc0f2bd2a88674e3e2dd1d8e42c2095f0144eac593.txt | sha256:e695098b6e600edcc3154bfc0f2bd2a88674e3e2dd1d8e42c2095f0144eac593 | sha256:e695098b6e600edcc3154bfc0f2bd2a88674e3e2dd1d8e42c2095f0144eac593 | yes |
| collaboration-path-v1 | s3://<RUNTIME_BUCKET>/semantic-context/vector-text/collaboration-path/71/712fff9257e7a11da309fc1bac36e6fd0689c3c5f371a76e47b764a67cac6230.txt | sha256:712fff9257e7a11da309fc1bac36e6fd0689c3c5f371a76e47b764a67cac6230 | sha256:712fff9257e7a11da309fc1bac36e6fd0689c3c5f371a76e47b764a67cac6230 | yes |

  - Each object name also ends in the same 64 hex characters.
  - No E6c stop trigger fired.
- Fetched text, REAL-AWS (human-provided):
  - paper-abstract-v1:
    - The text starts "Representative paper".
    - It has Title, Work ID, Year, Venue, Authors and Source dataset lines.
    - It ends "Summary basis: bibliographic metadata only; no abstract text".
    - It has no Citations line and no Abstract line.
  - collaboration-path-v1:
    - The text starts "Collaboration path".
    - It has Pair ID X3, Window 1000-2027, From and To lines, and "Outcome: no path (different-components)".

## Embedding model and renderer versions (E7, E8)
- embeddingModelVersion voyage:voyage-4-lite:1024 and embeddingProvider voyage, in ingest-smoke.json, ingest-full-3.json and ingest-rerun.json. REAL-AWS.
- smoke.json embeddingModelVersion voyage:voyage-4-lite:1024. REAL-AWS.
- storage-vector-ingest _config.json (human-provided), REAL-AWS:
  - embedding.provider voyage, embedding.model-version voyage:voyage-4-lite:1024, embedding.dimension 1024;
  - ingest.max-attempts-per-shard 3, ingest.retry-generation 0, ingest.on-text-change Replace;
  - s3vectors.bucket <VECTOR_BUCKET>.
- The dry run reports the same model version with embeddingProvider dry-run-deterministic. LOCAL/FIXTURE.
- rendererVersion is the same in all four ingest reports (REAL-AWS for the live reports):
  rag-render.v2+researcher-profile.t3+collaboration-community.t3+paper-summary.t3+collaboration-path.t3+topic-institution-summary.t3+chunk.single1+abstracts-disabled
- The embedding-render _config.json embedding.renderer-version literal is the same string. REAL-AWS (human-provided).
- Other keys in that _config.json, REAL-AWS (human-provided):
  - the five embedding.index.* names, matching the five index names;
  - embedding.queue.label all;
  - embedding.queue.max-documents-per-shard 200;
  - embedding.queue.max-text-characters 100000.
- abstractTextPolicy: "disabled: paper-abstract index holds generated paper summaries". REAL-AWS.

## Provenance (E10)
- Provenance objects, REAL-AWS (human-provided):
  - embedding-render:
    - s3://<RUNTIME_BUCKET>/reports/embedding-render/run-d3deee7f542c5d999d8904c85948d9cc/_provenance.json (2,469 bytes)
    - _config.json (888 bytes) and _manifest.json (652 bytes) in the same prefix
    - inputUris: the source manifest below
    - outputUris: the queue manifest below
  - storage-vector-ingest:
    - s3://<RUNTIME_BUCKET>/reports/storage-vector-ingest/run-3419d8923ecaedfe3890e62a9b450ef1/_provenance.json (2,549 bytes)
    - _config.json (507 bytes), _manifest.json (664 bytes) and an invocations/ prefix in the same prefix
    - manifestChecksum sha256:2742e9f63fd6121f65cc7c5d3248de190192c73bd0c71b002b07a749dccc6129
    - inputUris: the queue manifest
    - outputUris: s3vectors://<VECTOR_BUCKET>/ for each of the five indexes, and the invocation-0002.json snapshot
    - inputRecordCount 17,429, outputRecordCount 17,429, rejectedRecordCount 0
  - storage-profile-source: the prefix reports/storage-profile-source/run-f2405a0b32425518a01f6377661e467c/ holds 3 objects. Missing from s3-evidence.txt: their names and the _provenance.json contents.
- From the held reports, REAL-AWS:
  - source manifest: s3://<RUNTIME_BUCKET>/semantic-context/profile-source/run-f2405a0b32425518a01f6377661e467c/source-manifest.json
  - queue manifest: s3://<RUNTIME_BUCKET>/semantic-context/embedding-queue/run-d3deee7f542c5d999d8904c85948d9cc/queue-manifest.json
  - ingest snapshots:
    - s3://<RUNTIME_BUCKET>/reports/storage-vector-ingest/run-3419d8923ecaedfe3890e62a9b450ef1/invocations/invocation-0001.json (one-shard smoke)
    - s3://<RUNTIME_BUCKET>/reports/storage-vector-ingest/run-3419d8923ecaedfe3890e62a9b450ef1/invocations/invocation-0002.json (completing invocation)
  - The re-run's snapshotUri is null.
  - deadLetterUris is empty in every live report.

## Smoke outcome (E12)
smoke.json reports passed 6, failed 0, skipped 2. REAL-AWS.

| Query | Kind | Index | Max rank | Rank | Status |
| --- | --- | --- | --- | --- | --- |
| LS01 | self-retrieval | researcher-profile-v1 | 1 | 1 | passed |
| LS02 | self-retrieval | researcher-profile-v1 | 1 | 1 | passed |
| LS03 | self-retrieval | researcher-profile-v1 | 1 | 1 | passed |
| LS04 | self-retrieval | researcher-profile-v1 | 1 | none | skipped: anchor-prefix res:c50320b2 is not resolved |
| LS05 | self-retrieval | researcher-profile-v1 | 1 | none | skipped: anchor-prefix res:d12c6cb9 is not resolved |
| LS06 | anchored-neighbour | collaboration-community-v1 | 5 | 1 | passed |
| LS07 | anchored-neighbour | collaboration-community-v1 | 5 | 1 | passed |
| LS08 | anchored-neighbour | topic-institution-summary-v1 | 5 | 4 | passed |

- --resolve mapping, as shown by the anchors in smoke.json (REAL-AWS):
  - res:bd69d46a=res:bd69d46a5b1794674e6768d37328722a
  - res:f9e5fa3f=res:f9e5fa3f80db02f13918482ef0032a8e
  - res:c50320b2 and res:d12c6cb9 were not passed.
- Why LS04 and LS05 were not resolved. LOCAL/FIXTURE (human-reported):
  - Neither prefix is in the subset's nodes/researcher.csv or in the profile-source mirror.
  - One prefix appears only in work-facts; the other appears nowhere.
- LS07 lists the anchor itself as its expected community entity. LS08 expected the anchor's seven topicIds, and topic:08abcf8be6e074e03c19e00cbf2b6b46 ranked 4th. REAL-AWS.

## Cost (E13)
| Line | Figure | Label |
| --- | --- | --- |
| AWS, before credits (S3, S3 Vectors, DynamoDB) | DEFERRED: <AWS_BEFORE_CREDITS>. It can only be read from Cost Explorer later, which lags by up to about a day. | REAL-AWS, to be filled |
| Voyage voyage-4-lite: tokens | 3,131,970 tokens. This is the account total from the Voyage dashboard. There is no before reading, so it is an upper bound for this phase's ingest and smoke. | REAL-AWS (human-reported) |
| Voyage: charged | $0, because 3,131,970 tokens is within the 200M-token free allowance | REAL-AWS (human-reported) |
| Voyage: list-price equivalent | about $0.06 (3,131,970 × $0.02 per 1M tokens = $0.0626) | REAL-AWS (human-reported) |
| Anthropic | $0. No synthesis is run in Phase 8, and the code has no Anthropic client. No console reading was supplied. | LOCAL/FIXTURE (repository fact) |
| Total | $0 charged so far, plus <AWS_BEFORE_CREDITS> | pending the AWS line |
| Budget remaining ($25 minus Total) | $25 minus <AWS_BEFORE_CREDITS> | pending the AWS line |

- Embed calls, as an input for the Voyage comparison:
  - run total 350. REAL-AWS (human-provided).
  - 4 (one-shard smoke) and 129 (completing invocation). REAL-AWS.
  - 0 on the re-run. REAL-AWS.
  - The dry run made no Voyage call. LOCAL/FIXTURE.
- The smoke's query embeddings also call Voyage. smoke.json does not report a call count.

## S3 object counts and sizes (E14)
aws s3 ls --recursive --summarize, from s3-evidence.txt. REAL-AWS (human-provided).

| Prefix | Total Objects | Total Size (bytes) |
| --- | --- | --- |
| s3://<RUNTIME_BUCKET>/semantic-context/vector-text/ | 17,429 | 8,876,087 |
| s3://<RUNTIME_BUCKET>/semantic-context/profile-source/run-f2405a0b32425518a01f6377661e467c/ | 8 | 21,479,959 |
| s3://<RUNTIME_BUCKET>/semantic-context/embedding-queue/run-d3deee7f542c5d999d8904c85948d9cc/ | 267 | 15,299,270 |
| s3://<RUNTIME_BUCKET>/reports/storage-profile-source/run-f2405a0b32425518a01f6377661e467c/ | 3 | 6,955 |
| s3://<RUNTIME_BUCKET>/reports/embedding-render/run-d3deee7f542c5d999d8904c85948d9cc/ | 3 | 4,009 |
| s3://<RUNTIME_BUCKET>/reports/storage-vector-ingest/run-3419d8923ecaedfe3890e62a9b450ef1/ | 5 | 37,043 |

- The vector-text object count (17,429) equals the vector count across the five indexes.
- vector-text is content-addressed and shared by runs. Its prefix is not scoped to this run.

## Not done in this phase
- No vectors, objects or ledger items were deleted or edited.
- Document-level skip-unchanged was not exercised live.
- The smoke's index counts were not obtained with the loader role (AccessDenied on s3vectors:ListVectors). The CLI counts with a non-loader profile stand in for them.
