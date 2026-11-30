# ScholarChain data lineage

Owner: documentation-engineer. Describes the repository at commit `1782097130f48f2e62c8cb276963dd446c3c1564`.

This document follows one path from a source dataset to a cited answer. Each hop gives the code that performs it, the provenance fields it writes, and the recorded runs that exercised it. Field names are given and data rows are not. A fact the repository does not hold is marked "not recorded". A fact only the live stack could confirm is marked "not replayed: needs the live stack".

Diagrams are Mermaid source, not rendered. Related: [docs/architecture.md](architecture.md), [docs/api.md](api.md), [docs/threat-model.md](threat-model.md), [docs/evaluation.md](evaluation.md), [README.md](../README.md), [docs/deliverables.md](deliverables.md), [reports/final-report.md](../reports/final-report.md).

```mermaid
flowchart LR
  A[datasets/dataset-manifest.yaml<br/>entry + sha256] --> B[Hadoop J01/J02<br/>normalised records + rejects]
  B --> C[Hadoop J05/J06b<br/>MatchCandidate]
  C --> D[DecisionPipeline<br/>MatchDecision]
  B --> E[Hadoop J09 export]
  D --> F[Spark Round 1-4<br/>Parquet tables + export manifest]
  E --> F
  F --> G1[(Neptune)]
  F --> G2[(DynamoDB)]
  F --> G3[(S3 snapshot + lineage)]
  G3 --> G4[(S3 Vectors)]
  G1 & G2 & G3 & G4 --> H[Evidence items<br/>EvidenceBundleView]
  H --> I[Typed claims, verified<br/>answer + QueryAudit]
```

## 0. Identifiers that carry lineage

The IDs are content-addressed. They are computed in [modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala](../modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala):

| ID | Function | Line |
| --- | --- | --- |
| Decision ID | `StableIds.decisionId` of `(sourceId, targetId, policyVersion, runId)` ([MatchDecision.scala:15](../modules/core/src/main/scala/scholarchain/core/model/MatchDecision.scala)) | 306 |
| Candidate ID | `StableIds.candidateId(entityKind, a, b, featureSetVersion)` ([MatchCandidate.scala:96-97](../modules/core/src/main/scala/scholarchain/core/model/MatchCandidate.scala)) | 329 |
| Evidence ID | `StableIds.evidenceId` | 360 |
| Bundle ID | `StableIds.bundleId(question, evidenceIds)` | 371 |
| Run ID | `StableIds.runId` | 390 |

The shared provenance record is core `Provenance` ([Provenance.scala:67-83](../modules/core/src/main/scala/scholarchain/core/model/Provenance.scala)). Its fields are `schemaVersion`, `runId`, `datasetId`, `manifestVersion`, `manifestChecksum`, `configHash`, `stage`, `gitCommit`, `inputUris`, `outputUris`, `inputRecordCount`, `outputRecordCount`, `rejectedRecordCount`, `rejectedRecordUris`, and `counters` (`group`, `name`, `value`). These fields cover what CLAUDE.md ("Provenance") requires.

## 1. Source dataset

| Item | Value |
| --- | --- |
| Manifest | [datasets/dataset-manifest.yaml](../datasets/dataset-manifest.yaml), owner dataset-engineer |
| Manifest version field | `manifest_version` (line 50), value `"2026-11-06.2"` |
| Example entry | `datasets[id=dblp]` (line 152) |
| Identity fields | `id`, `source_type`, `snapshot.id`, `snapshot.release_date`, `snapshot.doi`, `snapshot.pinned` |
| Checksum fields | `checksums.upstream.value` (`md5:` form, publisher's), `checksums.upstream.how_verified`, `checksums.acquisitions[].path`, `.sha256` (`sha256:` form), `.bytes`, `.snapshot_label`, `.parent_snapshot`, `.byte_range`, `.bounded_prefix`, `.corpus_complete`, `.synthetic`, `.verification.{verified_on, command, method, result}` |
| Committed sample fields | `samples[].path`, `.sha256`, `.bytes`, `.record_count`, `.snapshot_label`, `.parent_snapshot`, `.derived_from`, `.synthetic`, `.provenance_sidecar` |
| S3 location templates | `s3_prefixes.raw`, `s3_prefixes.sample` (templated on `${SCHOLARCHAIN_RAW_BUCKET}`, resolved at load time; no bucket is written in the manifest) |

The conventions are written at the top of the manifest (lines 1-49): checksums use the `sha256:<hex>` form, a bounded prefix or sample never carries the snapshot ID, and raw downloads are write-once with a `.prov.json` sidecar.

## 2. Hadoop outputs, counters, and rejects

| Item | Source |
| --- | --- |
| Driver | `scholarchain.hadoop.pipeline.PipelineDriver` ([PipelineDriver.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/pipeline/PipelineDriver.scala)); jobs in [modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/](../modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/) |
| Input check | Before any job, every input is hashed and compared with its manifest entry (by dataset and path, in `samples[]` or `checksums.acquisitions[]`). A mismatch stops the run ([modules/hadoop/README.md](../modules/hadoop/README.md), "Input verification"; [InputVerification.scala:38-41](../modules/hadoop/src/main/scala/scholarchain/hadoop/pipeline/InputVerification.scala)). |
| Recorded inputs | Each input is one counter in group `scholarchain.inputs` of the J01 or J02 sidecar, named `<path>\|<sha256>\|label=...\|parent=...\|synthetic=...\|listed=...` (README, "What a run records"). Each checksum also feeds `configHash`. |
| Output path | `<root>/<stage>/dataset=<id>/snapshot=<snapshot>/run=<run ID hex>/<output>/part-r-NNNNN` (README, "Rules every job follows") |
| Sidecar | `_provenance.json`, a core `Provenance`, written after each job finishes with the real counters, once for the job and once per output directory; `_job-parameters.json` holds the parameters behind `configHash` (README, "Provenance") |
| Embedded provenance | Each record carries a `Provenance` that describes its own transformation (`inputRecordCount` is the group size, `outputRecordCount` 1) (README, "Provenance") |
| Counters | Required names in group `scholarchain`: `INPUT`, `ACCEPTED`, `REJECTED`, `REJECTED_FIELD`, `DUPLICATE`, `CONFLICT`, `OVERSIZE_BLOCK`, `OVERSIZE_AUTHOR_TEAM`, `EMITTED_PAIR`, `MISSING_KEY`, `SCHEMA_FAILURE`. Other groups: `scholarchain.rejected`, `scholarchain.output`, `scholarchain.files`, `scholarchain.detail`, `scholarchain.max`, `scholarchain.parameters`, `hadoop.task` (README, "Rules every job follows") |
| Rejected records | `<job output>/rejected/v1/part-r-*`, one `RejectedRecord` per line ([HadoopRecords.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/common/HadoopRecords.scala)) with `schemaVersion`, `job`, `runId`, `datasetId`, `sourceUri`, `sourceOffset`, `reason`, `scope`, `detail`, `rawSha256`, `raw`, `rawTruncated` (README, "Rejected records") |
| Chain safety | A job refuses an upstream output unless its `_provenance.json` is present, valid, and states the part-file count and bytes on disk. A same-size edit of a part file is a stated known limit (README, "Rules every job follows", row "Chain safety") |

**Run that exercised this hop.** `h-hadoop-local-export/20261125T140351Z-e8e736`: [raw](../experiments/results/raw/h-hadoop-local-export/20261125T140351Z-e8e736/), [derived tables](../experiments/results/derived/h-hadoop-local-export/20261125T140351Z-e8e736/tables.md), [manifest](../experiments/manifests/h-hadoop-local-export.json). It is a LOCAL run (LocalJobRunner, mode `raw-dblp-prefix-spread`) at commit `77d33763eb9982d3ad972d59fb4a02738989756b` with dataset manifest version `2026-11-06.2` (manifest fields `git_commit_under_test`, `dataset_manifest_version`). Every job row in the derived table has `equal_run1_run2` = `True`, so the two runs in that run matched. The manifest's hypothesis says it "says nothing about Hadoop on EMR". Hadoop was not run on EMR ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Human decisions").

## 3. MatchCandidate

| Item | Source |
| --- | --- |
| Producer | J05a/J05b/J05c blocking and J06a/J06b candidate join ([BlockingTasks.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/BlockingTasks.scala), [BlockingKeys.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/blocking/BlockingKeys.scala), [CandidateFeatures.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/blocking/CandidateFeatures.scala)) |
| Output | `J06b-CandidateJoin/.../match-candidates` (path read by entity resolution in [RunLayout.scala:32](../modules/entity-resolution/src/main/scala/scholarchain/er/pipeline/RunLayout.scala)) |
| Contract | [MatchCandidate.scala:69-80](../modules/core/src/main/scala/scholarchain/core/model/MatchCandidate.scala), owner domain-engineer |
| Lineage fields | `candidateId`, `entityKind`, `left` and `right` (`RecordRef`: `recordId`, `source`, `sourceKey`), `blockingKeys` (`keyType`, `keyValue`), `featureSetVersion`, `numericFeatures`, `categoricalFeatures`, `provenance` |

**Run that exercised this hop.** The same H run. Its derived table has rows `J06a-CandidatePairs` and `J06b-CandidateJoin` for dataset `crossref+dblp+openalex` ([derived tables](../experiments/results/derived/h-hadoop-local-export/20261125T140351Z-e8e736/tables.md)).

## 4. MatchDecision

| Item | Source |
| --- | --- |
| Producer | `scholarchain.er.pipeline.DecisionPipeline` ([DecisionPipeline.scala:75-90](../modules/entity-resolution/src/main/scala/scholarchain/er/pipeline/DecisionPipeline.scala)): exact identifiers first, then the ordered policy per candidate, then work merges and constrained clustering |
| Policy | [er-policy-v2.json](../modules/entity-resolution/src/main/resources/er-policy/er-policy-v2.json), history in [POLICY-CHANGELOG.md](../modules/entity-resolution/src/main/resources/er-policy/POLICY-CHANGELOG.md) |
| Output | `<out-dir>/er-run/run=<run id>/decisions/{accepted,rejected,unresolved,conflict}`, core `MatchDecision` JSON Lines (gzip), each with a `_provenance.json` sidecar (DecisionPipeline.scala:86-89) |
| Contract | [MatchDecision.scala:29-44](../modules/core/src/main/scala/scholarchain/core/model/MatchDecision.scala); outcomes `ACCEPTED`, `REJECTED`, `UNRESOLVED`, `CONFLICT` ([Enums.scala:43-47](../modules/core/src/main/scala/scholarchain/core/model/Enums.scala)) |
| Lineage fields | `decisionId`, `sourceId`, `targetId`, `features`, `decision`, `confidence`, `reasonCodes`, `rulesFired`, `policyVersion`, `modelVersion`, `runId` (must equal `provenance.runId`), `decidedAt` (audit metadata only, feeds no ID), `provenance` |

**Runs that exercised this hop.** The Phase 5 decision run. Its records sit under `docs/agent-runs/phase-05/`, which is outside the sources used for this document. Phase 16 group 1 recomputed the entity-resolution metrics offline from the Phase 5 review queue and decision counts: run `p16-offline-eval/20261130T015925Z-cee40b`, file [g1-entity-resolution.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g1-entity-resolution.json), reported in [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), section 3.1. Real LLM adjudication was not run ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), open item 5).

## 5. Spark outputs

| Item | Source |
| --- | --- |
| Decision input | [Inputs.scala:21-56](../modules/spark/src/main/scala/scholarchain/spark/phase6/Inputs.scala) decodes core `MatchDecision` lines with core's codec. [DecisionRules.scala:7-17](../modules/spark/src/main/scala/scholarchain/spark/phase6/DecisionRules.scala) reads the single `path:` entry of `rulesFired`, and keeps the lowest path order when an unordered pair is duplicated. |
| Round 1 | [Round1GraphBuild.scala](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round1GraphBuild.scala): Parquet under `<output>/tables/<table>/includeProbabilisticMerges=<mode>/`, a core `Provenance` sidecar per table, and `<output>/run-manifest.json` with inputs, versions, counts, invariants, and stage metrics. A hard invariant failure fails the run. |
| Rounds 2 and 3 | Round 2 reads only Round 1 tables after checking the Round 1 manifest's SHA-256, run ID, status, schemas, and row counts ([Round2GraphAnalytics.scala:20-27](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round2GraphAnalytics.scala), check at about line 201-209). Round 3 computes communities, bridges, and paths ([Round3GraphAnalytics.scala:19-25](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round3GraphAnalytics.scala)). |
| Round 4 export | [Round4Exports.scala:19-24](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round4Exports.scala): window comparison, summaries, export. `possible_same` rows are never exported as edges. |
| Export manifest | The SHA-256 of `export-manifest.json` is the `manifestChecksum` of every storage load run's provenance ([ExportManifest.scala:20-21](../modules/storage/src/main/scala/scholarchain/storage/phase6/ExportManifest.scala)) |

**Runs that exercised this hop.**

| Run | Outcome | Evidence |
| --- | --- | --- |
| `a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1` | All five rounds `COMPLETE` on EMR | [raw](../experiments/results/raw/a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1/), [derived tables](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1/tables.md) |
| `a-emr-spark-min-capacity-dev/20261125T133705Z-9a3987` and `20261125T154432Z-5ba77d` | No round rows. Manifest version 1 "failed twice at create time" | [derived 9a3987](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T133705Z-9a3987/tables.md), [derived 5ba77d](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T154432Z-5ba77d/tables.md), [manifest](../experiments/manifests/a-emr-spark-min-capacity-dev.json) `version_note` |
| `b-emr-spark-scaleout-dev/20261125T221413Z-8fc3d7` | No round rows. B version 1 failed (AddInstanceFleet target must exceed 0) | [derived](../experiments/results/derived/b-emr-spark-scaleout-dev/20261125T221413Z-8fc3d7/tables.md); [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), result 5 |

B version 2 ran rounds on EMR, but its raw data is held outside the repository and is not published (Phase 15 gate, open item 1).

## 6. Stores

| Store | Loader and code path | Provenance written | Who runs it |
| --- | --- | --- | --- |
| Neptune | [NeptunePrepMain.scala:13-25](../modules/storage/src/main/scala/scholarchain/storage/loader/NeptunePrepMain.scala) builds openCypher CSV files offline from a local copy of the Round 4 export ([NeptuneBulkPrep.scala](../modules/storage/src/main/scala/scholarchain/storage/loader/NeptuneBulkPrep.scala), [OpenCypherCsv.scala](../modules/storage/src/main/scala/scholarchain/storage/neptune/OpenCypherCsv.scala)). [NeptuneLoader.scala:21-23](../modules/storage/src/main/scala/scholarchain/storage/neptune/NeptuneLoader.scala) builds the bulk-loader request. | The export run ID is written as a CSV cell (NeptuneBulkPrep.scala:401) and as a `sourceRunId` property (line 812). Pointer mappings go to `provenance/supporting-works-uri-mapping.jsonl` and `provenance/maximum-team-works-uri-mapping.jsonl`, which are never uploaded to the load source (lines 47-51). Rejected rows go through `RejectedRecords`. | A human submits the bulk load (NeptuneLoader.scala:23) |
| DynamoDB (ResearcherMetricCache, EntityLinkCache) | [Phase6Loads.scala:142-149](../modules/storage/src/main/scala/scholarchain/storage/loader/Phase6Loads.scala): `researcher_metrics` and `researcher_community` to the metric cache, `resolves_to` to the entity-link cache | [LoadRecorder.scala:14-24](../modules/storage/src/main/scala/scholarchain/storage/provenance/LoadRecorder.scala) `LoadFacts`: `stage`, `datasetId`, `manifestChecksum`, `gitCommit`, `config`, `inputUris`, `outputUris`, `inputRecordCount`, `outputRecordCount`, and more; a `RunLedgerEntry` (`runId`, `stage`, `status`, `startedAt`, `finishedAt`, `provenanceUri`, `failureReason`) ([StoreRecords.scala:115-124](../modules/core/src/main/scala/scholarchain/core/model/StoreRecords.scala)) | A human, with loader credentials |
| S3 lineage objects | Phase6Loads: the same entity links as JSON Lines, and `work_member` lineage (DERIVED_FROM) as JSON Lines | Immutable objects; artifact entries record `name`, `uri`, `format`, `recordCount`, `sha256`, `bytes` (`ArtifactOutput`, LoadRecorder.scala:58-66) | A human |
| S3 collaboration snapshot | [CollaborationSnapshotMain.scala:17-29](../modules/storage/src/main/scala/scholarchain/storage/loader/CollaborationSnapshotMain.scala): directory, community, and metric part files | Each part records its key, record count, byte size, and SHA-256 ([CollaborationSnapshot.scala:22](../modules/storage/src/main/scala/scholarchain/storage/snapshot/CollaborationSnapshot.scala)); RunLedger and ArtifactRegistry items | A human. The Phase 14 deployment record lists the snapshot build as HUMAN-RUN ([records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md), section 2, step 1) |
| S3 Vectors | [SemanticIngestMain.scala:20-28](../modules/rag/src/main/scala/scholarchain/rag/ingest/SemanticIngestMain.scala) reads a profile-source manifest and drives [VectorIngestionDriver.scala](../modules/storage/src/main/scala/scholarchain/storage/ingest/VectorIngestionDriver.scala) | Vector metadata ([VectorMetadataCodec.scala:77-96](../modules/storage/src/main/scala/scholarchain/storage/vectors/VectorMetadataCodec.scala)): `documentType`, `windowStart`, `windowEnd`, `sourceDataset`, `topicIds`, `institutionIds`, `textUri`, `embeddingModelVersion`, `runId`, `entityId`, `chunkOrdinal`, `schemaVersion`. Dead letters record `shardId`, `vectorKey`, `entityId`, `kind`, `reasons`. | A human ("run by a human, never by sbt check", SemanticIngestMain.scala:20) |
| OpenSearch | Not deployed ([docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), section 2, group 3) | none | none |

**Runs that exercised this hop.**

- The load runs themselves are not experiment runs. The Phase 15 gate cites `docs/agent-runs/phase-08/vector-ingestion-evidence.md` for vector ingestion (not read for this document). Records of the Neptune and DynamoDB loads are outside the sources used here.
- `p16-offline-eval/20261130T015925Z-cee40b`, group 2, scanned the Neptune load CSVs for referential integrity, duplicates, and orphans, and ran a sampled provenance audit. The CSVs are an input held outside the repository ([g2-graph.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g2-graph.json); report section 3.2).
- `e-retrieval-modes-dev` runs [20261128T210849Z-cbd74e](../experiments/results/raw/e-retrieval-modes-dev/20261128T210849Z-cbd74e/) (probe), [20261128T211227Z-abd8b1](../experiments/results/raw/e-retrieval-modes-dev/20261128T211227Z-abd8b1/), and [20261128T212103Z-0f868b](../experiments/results/raw/e-retrieval-modes-dev/20261128T212103Z-0f868b/) read the loaded graph through `GET /v1/graph/nodes/{seed}/neighbors` and the vector indexes through S3 Vectors `QueryVectors` ([manifest](../experiments/manifests/e-retrieval-modes-dev.json) `hypothesis`). The derived table records that the community index fell back to `researcher-profile-v1` ([derived tables](../experiments/results/derived/e-retrieval-modes-dev/20261128T211227Z-abd8b1/tables.md)).

## 7. Evidence bundle

| Item | Source |
| --- | --- |
| Builder | `retrieve` and `bundle` stages ([Workflow.scala:579-580](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala)), `EvidenceBuilder` ([Evidence.scala:263](../modules/rag/src/main/scala/scholarchain/rag/workflow/Evidence.scala)) |
| Evidence item | [Evidence.scala:75-88](../modules/rag/src/main/scala/scholarchain/rag/workflow/Evidence.scala): `evidenceId`, `kind`, `subjects`, `statement`, `facts`, `sourceRecordIds` (stable IDs of the records read), `window`, `sourceRunId` (the producing run), `metricVersion` (stored data version), `score`, `pointer` (vector key and text URI, or supporting-works URI), `excerpt` (semantic items only, untrusted) |
| Bundle | `EvidenceBundleView` (`collab-evidence-bundle.v2`) keeps deterministic and semantic evidence in separate lists. `bundleId` = `StableIds.bundleId` of the question and every evidence ID ([Evidence.scala:205-211](../modules/rag/src/main/scala/scholarchain/rag/workflow/Evidence.scala)). Bounds: `BundleBudget(maxDeterministic = 80, maxSemantic = 12)`, and a truncation note is added past them (Evidence.scala:199-203). |
| API exposure | `GET /v1/evidence/{evidenceId}` returns `provenance.{sourceRunId, metricVersion, sourceRecordIds, bundleIds, queryIds}`, `sourceRecord`, a bucket-free `sourcePath`, `graphPath`, and `textPointer` ([EvidenceService.scala:115-149](../modules/services/src/main/scala/scholarchain/services/app/EvidenceService.scala)). See [docs/api.md](api.md). |

## 8. Cited answer

| Item | Source |
| --- | --- |
| Drafting | `AnswerSynthesisAgent` ([Synthesis.scala:179](../modules/rag/src/main/scala/scholarchain/rag/workflow/Synthesis.scala)). A draft claim is "untrusted until verified" (Synthesis.scala:48). |
| Verification | `TypedClaimVerifier.verify(drafts, bundle)` ([Workflow.scala:645](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala); rules at [Typed.scala:609-650](../modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala)). A claim cites exactly one evidence item. The subject, window, and value must match the stored item. A different value is CONFLICTING, any other failed rule is UNSUPPORTED, and a dataset excerpt is never VERIFIED. |
| Answer text | Only VERIFIED claims, rendered by `ClaimTemplates` from the bound evidence. Fenced, unverified dataset excerpts are shown under the "dataset excerpt (unverified)" heading ([Workflow.scala:64-70](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala)). |
| Response fields | `evidenceBundleId`, `evidenceIds`, per-claim `verificationStatus` and `evidenceIds` ([QueryService.scala:426-447](../modules/services/src/main/scala/scholarchain/services/app/QueryService.scala); [ExplainService.scala:103-111](../modules/services/src/main/scala/scholarchain/services/app/ExplainService.scala)) |
| Audit | `AuditRecord` (`collab-audit.v3`, [Audit.scala:36-60](../modules/rag/src/main/scala/scholarchain/rag/workflow/Audit.scala)): `requestId`, `questionSha256`, hashed `plan`, `resolvedResearcherIds`, `bundleId`, `evidenceIds`, `metricVersions`, `graphRunIds`, `prompts` (label and SHA-256), `schemaVersions`, `modelId`, token counts, `stageLatencyMillis`, `verification`, `outcome`, `abstentionReason`, `answerSha256`. It is written create-once to the QueryAudit table ([CollaborationStores.scala:449-462](../modules/storage/src/main/scala/scholarchain/storage/dynamodb/CollaborationStores.scala)). No answer is served without its audit ([Workflow.scala:30-31](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala)). |

**Runs that exercised hops 7 and 8.**

- `d1-query-load-1task-dev` runs [20261126T135950Z-749c1c](../experiments/results/raw/d1-query-load-1task-dev/20261126T135950Z-749c1c/) and [20261126T141634Z-da4249](../experiments/results/raw/d1-query-load-1task-dev/20261126T141634Z-da4249/). Their derived per-stage tables list the stages `plan`, `resolve`, `retrieve`, `bundle`, `synthesize`, and `verify` for answered requests ([derived da4249](../experiments/results/derived/d1-query-load-1task-dev/20261126T141634Z-da4249/tables.md)). D1 is one question asked repeatedly ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), "Human decisions").
- `p16-offline-eval/20261130T015925Z-cee40b`, group 4, parsed claims and cited evidence from the D1 `results.jsonl` and checked IDs and numbers against the load CSVs ([g4-answers.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g4-answers.json); report section 3.4). Claim support is measured against the system's own verifier, with no independent review of those statuses (Phase 16 gate, criterion 1).
- `f-task-recovery-dev` runs [20261126T143417Z-5e4f7b](../experiments/results/raw/f-task-recovery-dev/20261126T143417Z-5e4f7b/) and [20261126T150123Z-04700a](../experiments/results/raw/f-task-recovery-dev/20261126T150123Z-04700a/) tested whether jobs and idempotency records survive a task replacement. They live in process memory ([manifest](../experiments/manifests/f-task-recovery-dev.json) `hypothesis`).
- The 37-question live answer mode never ran, because of the cost cap ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), open item 3).

## 9. Known gaps in the lineage record

| Gap | Source |
| --- | --- |
| A same-size edit of a Hadoop part file passes the chain-safety check | [modules/hadoop/README.md](../modules/hadoop/README.md), "Rules every job follows", row "Chain safety" |
| `provenance.json` differs on regeneration in all 14 published runs (commit line and hashes only, per the orchestrator's diff of one run) | [docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), open item 7 |
| B version 2 raw runs are held outside the repository and not published | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), open item 1 |
| The H rerun is not reproducible from the repository alone: the published H checksums are keyed HMACs that need the data-root key | [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), section 2, group 7 |
| An end-to-end replay of the bounded pipeline was not done (stack torn down; EMR submit is human-only) | Same report, section 2, group 7 |
| Neptune and DynamoDB load run IDs and counts | not recorded in the sources used for this document |
