STATUS: COMPLETE. Every item in the Phase 7 work order is met. All agent work passed review (code-reviewer APPROVE on every round) and sbt check exit 0. The human verified the S3, DynamoDB and S3 Vectors paths
  with the live integration suite (3 passed, 1 skipped at that point), and then verified the Neptune items in a human-run burst: the bulk load of nodes and edges reached LOAD_COMPLETED with 0 errors;
  BoundedAwsIntegrationSuite ran 4 total, 0 failed, 0 ignored; the integration-test role can read but not write; the loader role cannot read; and the burst stack was destroyed, 28 of 28, with nothing left running.
  The previous BLOCKED-ON was only the missing Neptune evidence, and that evidence now exists. The items still open (git-history secret scan, the second commit, the billing check, and a pipeline script for sync and upload) are not work-order deliverables. They are listed under RISKS and MANUAL ACTION REQUIRED.
  OWNER: orchestrator (routing only; authored no artifacts). Contributing agents: domain-engineer, dependency-updater, build-engineer, storage-engineer, infra-engineer. Reviewer: code-reviewer (read-only). Human: 
  every AWS, Docker and Terraform action, the Neptune burst, and all files under docs/agent-runs/phase-07/.
  WORK ORDER: Phase 7 storage layer.
  - S3 ports, adapters, loaders and contract tests: raw, curated, graph, semantic-context, reports and logs prefixes; versioned keys; run manifests; content hashes; source refs.
  - Neptune bulk-load files (openCypher) for Researcher, Work, Venue, Institution and Topic.
    - Edges: AUTHORED, COAUTHORED_WITH, PUBLISHED_IN, AFFILIATED_WITH and HAS_TOPIC. COAUTHORED_WITH carries properties.
    - Also: researcher metrics, idempotent IDs, parameterised openCypher, and read-only runtime credentials.
    - RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY writers are built but not bulk-loaded (human decision).
  - DynamoDB tables: RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry and ResearcherMetricCache.
  - S3 Vectors: five v1 indexes.
  - OpenSearch is not used, and the reason is documented.
  - A bounded AWS integration suite behind a gate.
  - A report covering schemas, keys, indexes, metadata, batch sizes, retry, idempotency, service limits and cleanup (modules/storage/STORAGE-DESIGN.md).
  FILES CREATED:
  - core: modules/core/src/main/scala/scholarchain/core/model/StoreRecords.scala; modules/core/src/main/scala/scholarchain/core/validation/AwsNames.scala; 
  modules/core/src/test/resources/golden/{ArtifactRecord,RunLedgerEntry,VectorMetadata}.json; modules/core/src/test/scala/scholarchain/core/StoreContractSuite.scala
  - build: project/RuntimeIsolation.scala
  - dependencies: records/dependency-updates/2026-11-17-phase07-storage-libs.md
  - storage docs: modules/storage/STORAGE-DESIGN.md
  - storage main (modules/storage/src/main/scala/scholarchain/storage/):
    - Sha256.scala; StorageError.scala
    - aws/{AwsClients,CredentialModules,DocumentJson}.scala
    - dynamodb/{BatchRetry,ConditionSemantics,DynamoKvTable,ItemCodecs,StoreRecords,Stores,TableSchemas}.scala
    - fakes/{InMemoryKvTable,InMemoryObjectStore,InMemoryVectorStore}.scala
    - loader/{NeptuneBulkPrep,NeptunePrepMain,ParquetExportReader,Phase6Loads,Rows}.scala
    - neptune/{GraphQueries,NeptuneGraphReader,NeptuneLoader,OpenCypherCsv}.scala
    - opensearch/OpenSearchWiring.scala; phase6/ExportManifest.scala
    - ports/{GraphBulkLoadPreparation,GraphReader,KeyValueTable,ObjectStore,VectorStore}.scala
    - provenance/{LoadRecorder,RejectedRecords}.scala; retry/{RateLimiter,RetryPolicy}.scala; s3/{S3Layout,S3ObjectStore}.scala
    - vectors/{S3VectorStore,S3VectorsRules,VectorBatchWriter,VectorIndexSpec,VectorMetadataCodec}.scala
  - storage test (modules/storage/src/test/scala/scholarchain/storage/):
    - BoundedLoadSuite.scala; WiringSuite.scala; aws/CredentialModulesSuite.scala
    - dynamodb/{DynamoKvTableSuite,InMemoryKeyValueContractSuite,ItemCodecSuite}.scala
    - loader/{NeptuneBulkPrepSuite,ParquetExportReaderSuite,Phase6LoadsSuite}.scala; neptune/NeptuneSuite.scala; retry/RetryPolicySuite.scala; s3/ObjectStoreSuite.scala
    - testkit/{CannedS3VectorsHttp,FixtureExport,FixtureIds,KeyValueContract,Records}.scala
    - vectors/{S3VectorStoreSuite,S3VectorsWireSuite,VectorSuite}.scala
  - storage test resources:
    - modules/storage/src/test/resources/fixtures/phase6/export-manifest.json
    - modules/storage/src/test/resources/fixtures/phase6/rows/{affiliated_with,authored,benchmark_pair,coauthor_edge,coauthor_supporting_work,has_topic,institution,path_hop,published_in,researcher,researcher_commu
  nity,researcher_metrics,resolves_to,topic,venue,work,work_member}.jsonl
  - storage integration: modules/storage/src/it/scala/scholarchain/storage/it/{AwsIntegrationGuard,BoundedAwsIntegrationSuite}.scala
  - storage docker-test: modules/storage/src/docker-test/scala/scholarchain/storage/dockertest/{DynamoDbLocalContractSuite,DynamoDbLocalGuards}.scala
  - storage stack: infra/terraform/storage/{budgets,dynamodb,iam,kms,outputs,providers,s3,s3vectors,variables,versions}.tf; infra/terraform/storage/terraform.tfvars.example; 
  infra/terraform/storage/.terraform.lock.hcl
  - burst stack: infra/terraform/neptune-burst/{bastion,iam,neptune,network,outputs,providers,variables,versions}.tf; infra/terraform/neptune-burst/terraform.tfvars.example; 
  infra/terraform/neptune-burst/.terraform.lock.hcl
  - cleanup: infra/scripts/cleanup/neptune-burst-destroy-checklist.md; infra/scripts/cleanup/storage-teardown-checklist.md
  - reports (human-written): docs/agent-runs/phase-07/{agent-report,storage-engineer-report,infra-engineer-report,review-and-fixes,neptune-burst-evidence,final-report}.md
  FILES MODIFIED:
  - build: .gitignore; build.sbt; project/Dependencies.scala; project/Packaging.scala
  - ledger: project/Versions.scala
  - core main: modules/core/src/main/resources/reference.conf; modules/core/src/main/scala/scholarchain/core/config/{ConfigKeys,ConfigLoader,ScholarChainConfig}.scala; 
  modules/core/src/main/scala/scholarchain/core/ids/{Ids,StableHash,StableIds}.scala; modules/core/src/main/scala/scholarchain/core/model/{Enums,RecordContracts}.scala; 
  modules/core/src/main/scala/scholarchain/core/wire/SchemaVersions.scala
  - core tests: modules/core/src/test/scala/scholarchain/core/{ConfigContractSuite,EnumWireSuite,Fixtures,SchemaVersionSuite,WireContractSuite}.scala
  - reports (human): docs/agent-runs/phase-07/commit.txt
  COMMANDS RUN:
  - Agents:
    - sbt check, run repeatedly; the final run exited 0
    - sbt storage/test; sbt "storage/testOnly ..." for reproductions and revert proofs
    - sbt storage/DockerTest/test; sbt storage/It/compile; sbt storage/It/test with the gate off
    - sbt storage/scalafmtAll, storage/Test/scalafmt, storage/It/scalafmt, storage/DockerTest/scalafmt
    - sbt export of the storage, rag, services and tests classpaths; sbt checkServicesRuntimeClasspath
    - a session-only sbt 'set storage/libraryDependencies ~= (_.filterNot(_.name == "sts"))' for the MINOR-7 revert proof
    - terraform fmt, init, validate, providers schema -json and providers lock (infra-engineer, no credentials, no plan or apply)
    - read-only grep and find, including the working-tree secret scan; aws-docs and Terraform registry lookups
  - Human, before the burst:
    - docker buildx imagetools inspect for amazon/dynamodb-local:3.3.2 and testcontainers/ryuk:0.14.0
    - sbt storage/DockerTest/test
    - trivy config on infra/terraform
    - in infra/terraform/storage: terraform init; terraform plan -var-file=local.secret.tfvars -out=storage.tfplan; terraform apply storage.tfplan; terraform plan -var-file=local.secret.tfvars -detailed-exitcode; 
  state backup
    - read-only post-apply checks: aws s3vectors get-vector-bucket and get-index (x5); aws dynamodb describe-table, describe-continuous-backups, describe-time-to-live, and scan --select COUNT on the 
  researcher-metric-cache table; aws s3api get-bucket-versioning, get-public-access-block, get-bucket-encryption, get-bucket-lifecycle-configuration
    - SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=scholarchain-it SCHOLARCHAIN_CONFIG_FILE=<dev config> sbt storage/It/test (several runs; the last one before the burst was on the final tree)
    - manual advisory lookups on OSV and the GitHub Advisory Database
  - Human, Neptune burst (from neptune-burst-evidence.md):
    - sync of the Round 4 export subset; NeptunePrepMain at commit 48c1691d9743cca50606dd6aa1e8a9d19e3dee6f; a local check that every edge refers to a node in the node files
    - in infra/terraform/neptune-burst: terraform plan, reviewed, then apply
    - SSH tunnel through the bastion, and an /etc/hosts entry for the cluster host
    - aws neptunedata start-loader-job (openCypher) for nodes/ and edges/, plus loader status checks
    - SCHOLARCHAIN_STORAGE_IT=1 SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1 AWS_PROFILE=scholarchain-it sbt storage/It/test through the tunnel
    - openCypher MATCH count and CREATE probe as scholarchain-it; MATCH count as scholarchain-loader
    - /etc/hosts entry removed and tunnel closed; terraform plan -destroy, reviewed, then apply
    - post-destroy read-only checks (Neptune clusters, instances and VPCs tagged Stack=neptune-burst, bastion instance, volume, S3 gateway endpoint, security group, bulk-load role, tag search)
    - deletion of the imported EC2 key pair scholarchain-bastion and its local key files
    - aws s3 cp --recursive of nodes/ and edges/ into graph/neptune-load/<run>/ in the artifact bucket, as the loader role
    - ssh-keygen and aws ec2 import-key-pair for the bastion key
  TEST RESULTS:
  - Agents, final tree:
    - sbt check exit 0. Test totals: core 600, storage 176, and 361, 186, 153 and 71 for the other modules. 0 failed.
    - sbt storage/DockerTest/test 22/22.
    - BoundedLoadSuite: 2,000 vectors in 20 PutVectors calls with 0 errors (the replay skipped all 2,000), and 500 DynamoDB conditional writes with 0 errors.
    - Revert proofs, where each new test fails without its fix:
      - vector wholesale refusal: 2 tests
      - MINOR-2/3: 3 tests
      - MINOR-7: 1 test
      - empty-array omission: 11 of 45 vector tests
      - missing-list decode: 7 of 45
      - distance metric from the spec: 2 of 41
  - Human:
    - DockerTest 22/22 against DynamoDB Local, with image digests verified. The first run was 17/19 (DynamoDB number canonicalisation, since fixed).
    - AWS integration suite before the burst, final tree: 3 passed (S3, DynamoDB, S3 Vectors), 1 skipped (Neptune, no cluster). Earlier runs found three problems, all fixed: the missing SDK sts module, the missing
  scholarchain.config-version in the runbook config, and AWS refusing empty-array metadata.
    - AWS integration suite during the burst (SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1): BoundedAwsIntegrationSuite 4 total, 0 failed, 0 ignored, so the Neptune test passed with the other three. (sbt: Passed: Total 4, Failed 0, Errors 0, Passed 4)
    - S3 Vectors live: written=3 on the first write, skippedUnchanged=3 on replay, and a query with a sourceDataset filter returned the written key.
  VALIDATION RESULTS:
  - Storage stack (human):
    - terraform plan: 28 to add, 0 to change, 0 to destroy. The apply succeeded, a second plan showed "No changes", and state was backed up.
    - Post-apply: the vector bucket and all 5 indexes are ENHANCED, float32, 1024 dimensions, cosine and KMS-encrypted, with 7 non-filterable keys. The ResearcherMetricCache count is 0. The artifact bucket is 
  versioned, with public access blocked, SSE-KMS and 4 lifecycle rules.
  - NeptunePrepMain (human), on the synced Round 4 subset (393 Parquet files, 1.3 GB):
    - Output: 10 files, 68,440 rows, 0 rejected, 104 seeds (79 benchmark, 25 top-metric:degree).
    - Nodes: 1,417 researchers, 11,803 works, 1,056 venues, 129 topics, 59 institutions (14,464 total).
    - Edges: 17,763 COAUTHORED_WITH, 24,003 AUTHORED, 104 AFFILIATED_WITH, 11,845 PUBLISHED_IN, 261 HAS_TOPIC (53,976 total).
    - Local referential check: all 10 start and end checks returned 0 missing nodes.
  - Burst plan (human): 28 to add, 0 to change, 0 to destroy. Checked:
    - no NAT gateway or Elastic IP;
    - SSH from one /32 only, and 8182 only from the bastion security group;
    - IMDSv2 required; Neptune not publicly accessible; IAM auth on; cluster scholarchain-dev-neptune on db.t4g.medium;
    - the bulk-load role is read-only on graph/neptune-load/, with KMS decrypt on the storage key and no write or delete data actions.
  - Bulk load (human):
    - nodes job 7ad785e7-764b-4909-bdb0-bbbe5d634593: LOAD_COMPLETED, 26 s, totalRecords 146,634;
    - edges job 9ddf5122-f213-4ddf-adb5-0909377b8de9: LOAD_COMPLETED, 50 s, totalRecords 285,956;
    - both jobs: duplicates, parsingErrors, datatypeMismatchErrors and insertErrors all 0.
    - This verifies the bulk-load role's S3 read, its KMS condition and the S3 gateway endpoint policy live.
  - Read-only access (human):
    - MATCH (n) RETURN count(n) as scholarchain-it gives 14464, which equals the node rows loaded.
    - CREATE as scholarchain-it returns AccessDeniedException.
    - MATCH as scholarchain-loader returns AccessDeniedException.
  - Burst destroy (human):
    - terraform plan -destroy: 0 to add, 0 to change, 28 to destroy. These were the burst resources and the 3 inline neptune-burst-* policies on the storage roles, with no storage-stack resources. Apply: Destroy 
  complete, 28 destroyed.
    - After the destroy: no Neptune clusters; no instances or VPCs tagged Stack=neptune-burst; the bastion instance is terminated; its volume, the S3 gateway endpoint and the security group return NotFound; the 
  bulk-load role returns NoSuchEntity.
    - The tag search listed those resources for a few minutes (index lag), and each one was then confirmed gone directly.
    - Cleanup-checklist checks: the storage roles keep only their own inline policies, and there are no Neptune snapshots, subnet groups or Elastic IPs (see neptune-burst-evidence.md).
    - The cluster existed for about 55 minutes. The storage stack stays up.
  - trivy config (human): 3 findings (2 MEDIUM, 1 LOW): Neptune audit logs, VPC flow logs and S3 access logging. All were accepted for cost. Nothing on IAM, ports, public access or encryption.
  - Advisories (human, manual):
    - OSV has no results for software.amazon.awssdk:sts, software.amazon.awssdk:sdk-core or commons-logging:commons-logging, searched by full coordinate. A positive control (org.apache.logging.log4j:log4j-core) 
  returned advisories, so the search works.
    - The GitHub Advisory Database also has none for sts.
    - The other SDK modules were not searched one by one.
    - DuckDB CVE-2026-111497 is mitigated in code.
  - Code review: APPROVE on every round. The rounds are R-1 to R-3, T-1, D-1 and L-1 to L-4 (see review-and-fixes.md).
    - No test was weakened.
    - One contract test changed by human decision: a missing topicIds or institutionIds now decodes to an empty list.
  - Working-tree secret scan: two AWS-key-shaped fake keys in tests were replaced. No real credentials were found.
  ASSUMPTIONS:
  - The input is the Phase 6 Round 4 export (stage-b/a01/round-4/export in the Phase 6 bucket). The export manifest's targetUri (.../phase-06/export) is wrong, so evidence pointers use the real export location.
  - Only the primary-refined role is loaded. Unwindowed tables come from the baseline 1000-2027 filing partition.
  - Neptune holds a bounded subset: benchmark researchers plus top-metric seeds. The graph is a rebuildable projection of the Phase 6 export, so no final snapshot is taken.
  - RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY are not bulk-loaded (human decision).
  - Bulk loads are submitted by a human with aws neptunedata start-loader-job. No code starts a load.
  - Embeddings are Voyage voyage-4-lite at 1024 dimensions, set by config, with no Bedrock. The live integration test used random vectors, not real embeddings.
  - The vector indexes take ENHANCED mode from the vector bucket's default (the provider has no index-mode argument). This was confirmed after the apply.
  - Region us-east-2, AWS provider pinned to 6.73.0, and local Terraform state on the human's machine, git-ignored and backed up.
  RISKS:
  - DuckDB CVE-2026-111497 (Brotli decoder out-of-bounds write) has no fixed release. Mitigations:
    - local reads only, from owner-only private copies;
    - footer codecs must be SNAPPY or UNCOMPRESSED (BROTLI, ZSTD and GZIP are refused);
    - size and SHA-256 are re-checked before every scan;
    - no DuckDB extensions are installed or loaded.
  - Accepted trivy findings: the burst ran with no Neptune audit log, VPC flow log or S3 access log, so there is no audit trail of the burst beyond CloudTrail.
  - S3 Vectors:
    - Reading `$exists: false` as "matches vectors without the key" is unverified; AWS documents only `$exists: true`.
    - `$ne` and `$nin` on a missing key are undocumented and not offered.
    - Size counting over-estimates, and the total-metadata limit uses 40 KB even on ENHANCED indexes, which allow 100 KB.
    - The fakes and the in-process endpoint share one rule set with the writer, so a wrongly documented rule would be wrong in all three. The live suite is the independent check.
  - MINOR-4: with batch sizes of 2 or 3, a refusal that applies to every vector costs about 3 calls per batch before the writer stops. The default of 100 is not affected.
  - MINOR-5: the sts guard misses a role_arn in the [default] profile when AWS_PROFILE is unset. The SDK then fails with its own error, and the suite fails rather than skips.
  - The billing check (Neptune instance hours stopping at the destroy) has not been done yet.
  - Only the node count was queried live (14,464). The edge count was not checked by a live query; the loader reported 0 errors of every kind.
  - AFFILIATED_WITH (104) and HAS_TOPIC (261) are sparse because the Phase 6 export holds that few rows for this subset. Institution- and topic-based graph retrieval in Phase 8 will have little to work with.
  - The Neptune cluster no longer exists. Any Phase 8 work that needs live graph queries needs another burst (create, load, test, destroy) and its cost, about 55 minutes of db.t4g.medium plus the bastion per
  burst.
  - No pipeline script exists for the sync, upload and LoadRecorder publish steps (BLOCKED-ON infra-engineer as a follow-up), so a human runs them by hand. This is not a work-order deliverable.
  - Git history has not been scanned for secrets (gitleaks pending).
  - The burst evidence, this report and commit.txt are not committed yet. The burst ran against commit 48c1691d9743cca50606dd6aa1e8a9d19e3dee6f.
  - Neptune load idempotency (re-running a load) was not demonstrated live; the load was run once. It relies on stable IDs and user-provided edge IDs.
  MANUAL ACTION REQUIRED:
  - Human: save this report, then commit the burst evidence, this report and commit.txt (Commit B), and record its hash in commit.txt.
  - Human: confirm that sbt check passes on the committed tree.
  - Human: gitleaks history scan.
  - Human: the billing check from neptune-burst-destroy-checklist.md section 4, about a day after the destroy.
  BLOCKED-ON OWNER: none for the Phase 7 work order. Follow-up only: infra-engineer (pipeline script for sync, upload and LoadRecorder publish).
  BLOCKED-ON EVIDENCE: none for the work order. The Neptune items that blocked the previous reports are closed by neptune-burst-evidence.md: LOAD_COMPLETED for both jobs with 0 errors; the integration suite at 4
  total and 0 failed; the read-only and denied checks; and the destroy of 28 resources with post-destroy checks. The pipeline-script follow-up has no evidence because no script exists.
  NEXT GATE (Phase 8 entry):
  - Phase 7 is committed from a clean tree (Commit B recorded in commit.txt), and sbt check passes on that commit.
  - The gitleaks history scan is run and its result recorded, or deferred by a recorded human decision.
  - The billing check confirms no Neptune hours after the destroy.
  - Phase 8 starts only on the human's instruction.
    - It uses storage only through the adapter ports (rag never builds AWS clients).
    - It does not change modules/storage, infra/terraform or the core storage config contracts without routing to their owners.
    - Any live Neptune use is a new, human-run burst, approved for cost before it starts and destroyed straight after.

