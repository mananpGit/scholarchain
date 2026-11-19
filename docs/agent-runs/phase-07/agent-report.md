STATUS: BLOCKED-ON. All agent work for the Phase 7 work order is complete, reviewed (code-reviewer APPROVE on every round) and passes sbt check. The live AWS checks for S3, DynamoDB and S3 Vectors passed on the
  final tree. The work order's Neptune items (bulk load, live openCypher queries, read-only runtime credentials) and the Neptune test of the bounded integration suite have been checked only against fixtures and
  stub clients. They need the human-run Neptune burst, so the phase cannot be marked COMPLETE yet.
  OWNER: orchestrator (routing only, authored no artifacts). Contributing agents: domain-engineer, dependency-updater, build-engineer, storage-engineer, infra-engineer. Reviewer: code-reviewer. Human: every AWS,
  Docker and Terraform action. 
  WORK ORDER: Phase 7 storage layer.
  - Ports, adapters, loaders and contract tests for ordinary S3 (raw, curated, graph, semantic-context, reports and logs prefixes; versioned keys; run manifests; content hashes; source refs).
  - Neptune: openCypher bulk-load files for Researcher, Work, Venue, Institution and Topic; AUTHORED, COAUTHORED_WITH, PUBLISHED_IN, AFFILIATED_WITH and HAS_TOPIC edges; RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY
  writers built but not bulk-loaded (human decision); COAUTHORED_WITH properties; researcher metrics; idempotent IDs; parameterised openCypher; read-only runtime credentials.
  - DynamoDB: RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry and ResearcherMetricCache.
  - S3 Vectors: five v1 indexes.
  - OpenSearch not used, with the reason documented.
  - Bounded AWS integration suite behind a gate.
  - A report covering schemas, keys, indexes, metadata, batch sizes, retry, idempotency, service limits and cleanup.
  FILES CREATED:
  - core: modules/core/src/main/scala/scholarchain/core/model/StoreRecords.scala; modules/core/src/main/scala/scholarchain/core/validation/AwsNames.scala;
  modules/core/src/test/resources/golden/{ArtifactRecord,RunLedgerEntry,VectorMetadata}.json; modules/core/src/test/scala/scholarchain/core/StoreContractSuite.scala
  - build: project/RuntimeIsolation.scala
  - dependencies: records/dependency-updates/2026-11-17-phase07-storage-libs.md
  - storage: modules/storage/STORAGE-DESIGN.md and every file under modules/storage/src/{main,test,it,docker-test} (listed in storage-engineer-report.md)
  - infra: infra/terraform/storage/*, infra/terraform/neptune-burst/*, infra/scripts/cleanup/neptune-burst-destroy-checklist.md, infra/scripts/cleanup/storage-teardown-checklist.md (listed in
  infra-engineer-report.md)
  - reports: docs/agent-runs/phase-07/{agent-report,storage-engineer-report,infra-engineer-report,review-and-fixes}.md
  FILES MODIFIED:
  - build: .gitignore; build.sbt; project/Dependencies.scala; project/Packaging.scala
  - ledger: project/Versions.scala
  - core main: modules/core/src/main/resources/reference.conf; modules/core/src/main/scala/scholarchain/core/config/{ConfigKeys,ConfigLoader,ScholarChainConfig}.scala;
  modules/core/src/main/scala/scholarchain/core/ids/{Ids,StableHash,StableIds}.scala; modules/core/src/main/scala/scholarchain/core/model/{Enums,RecordContracts}.scala;
  modules/core/src/main/scala/scholarchain/core/wire/SchemaVersions.scala
  - core tests: modules/core/src/test/scala/scholarchain/core/{ConfigContractSuite,EnumWireSuite,Fixtures,SchemaVersionSuite,WireContractSuite}.scala
  COMMANDS RUN: 
  - Agents:
    - sbt check, run repeatedly; the final run exited 0
    - sbt storage/test
    - sbt "storage/testOnly ..." for the reproductions and revert proofs
    - sbt storage/DockerTest/test
    - sbt storage/It/compile, and sbt storage/It/test with the gate off
    - sbt storage/scalafmtAll, storage/It/scalafmt and storage/DockerTest/scalafmt
    - sbt export of storage, rag, services and tests classpaths
    - sbt checkServicesRuntimeClasspath
    - terraform fmt, init, validate, providers schema -json and providers lock (infra-engineer, no credentials)
    - read-only grep and find, including the working-tree secret scan
    - aws-docs lookups
  - Human:
    - docker buildx imagetools inspect for amazon/dynamodb-local:3.3.2 and testcontainers/ryuk:0.14.0
    - sbt storage/DockerTest/test
    - trivy config on infra/terraform
    - in infra/terraform/storage: terraform init; terraform plan -var-file=local.secret.tfvars -out=storage.tfplan; terraform apply storage.tfplan; terraform plan -var-file=local.secret.tfvars -detailed-exitcode;
  state backup
    - read-only post-apply checks: aws s3vectors get-vector-bucket and get-index (x5); aws dynamodb describe-table, describe-continuous-backups, describe-time-to-live, and scan --select COUNT on the
  researcher-metric-cache table; aws s3api get-bucket-versioning, get-public-access-block, get-bucket-encryption, get-bucket-lifecycle-configuration
    - SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=scholarchain-it SCHOLARCHAIN_CONFIG_FILE=<dev config> sbt storage/It/test (several runs; the final one on 2026-11-19 at 10:11 AM)
    - manual advisory lookups for software.amazon.awssdk:sts 2.57.8 on the GitHub Advisory Database and OSV
  TEST RESULTS:
  - Agents, final tree:
    - sbt check exit 0. Test totals: 600 (core), 176 (storage), and 361, 186, 153 and 71 for the other modules. 0 failed.
    - sbt storage/DockerTest/test 22/22.
    - BoundedLoadSuite: 2,000 vectors, 20 PutVectors calls, 0 errors, replay skipped 2,000; 500 DynamoDB conditional writes, 0 errors.
  - Human:
    - DockerTest 22/22 against DynamoDB Local, with the image digests verified. The first run was 17/19, which exposed the DynamoDB number-canonicalisation bug, since fixed.
    - AWS integration suite on the final tree, 2026-11-19 10:11 AM: 3 passed (S3, DynamoDB, S3 Vectors), 1 skipped (Neptune, no cluster). Earlier runs found three problems, all fixed: the missing SDK sts module,
  the missing scholarchain.config-version in the runbook config, and AWS refusing empty-array metadata.
  VALIDATION RESULTS:
  - Storage stack (human):
    - terraform plan: 28 to add, 0 to change, 0 to destroy.
    - Apply succeeded, and a second plan showed "No changes".
    - Post-apply checks: the vector bucket and all 5 indexes are ENHANCED, float32, 1024 dimensions, cosine, KMS-encrypted, with 7 non-filterable keys. The ResearcherMetricCache count is 0. The artifact bucket is
  versioned, with public access blocked, SSE-KMS and 4 lifecycle rules.
  - trivy config: 3 findings (2 MEDIUM, 1 LOW): Neptune audit logs, VPC flow logs and S3 access logging. All accepted for cost. No findings on IAM, ports, public access or encryption.
  - Advisories (human, manual, 2026-11-19): OSV has no results for software.amazon.awssdk:sts, software.amazon.awssdk:sdk-core or commons-logging:commons-logging, searched by full coordinate. A positive control (org.apache.logging.log4j:log4j-core) returned advisories, so the search works. The GitHub Advisory Database also has none for sts. The other SDK modules were not searched one by one. DuckDB CVE-2026-111497 is mitigated in code.
  - Code review: APPROVE on every round. The rounds and findings are recorded in storage-engineer-report.md and infra-engineer-report.md.
  - Working-tree secret scan: two fake keys shaped like AWS key IDs were replaced in tests. No real credentials were found.
  ASSUMPTIONS:
  - The Phase 6 Round 4 export at s3://scholarchainmpate372-phase6/scholarchain/phase-06/stage-b/a01/round-4/export/ is the input.
  - Only the primary-refined role is loaded.
  - Unwindowed tables come from the baseline 1000-2027 filing partition.
  - The export manifest targetUri (.../phase-06/export) is wrong. Evidence pointers use the real export location.
  - Embeddings are Voyage voyage-4-lite at 1024 dimensions, set by config. No Bedrock. The live integration test used random vectors, not real embeddings.
  - Neptune is a bounded subset: benchmark researchers plus top-metric seeds.
  RISKS:
  - DuckDB CVE-2026-111497 (Brotli decoder out-of-bounds write) has no fixed release. Mitigation: local reads only; each file is copied to an owner-only directory; the footer codecs must be SNAPPY or UNCOMPRESSED
  (BROTLI, ZSTD and GZIP are refused); the size and SHA-256 are re-checked before every scan; no DuckDB extensions are installed or loaded.
  - The three accepted trivy findings mean no Neptune audit log, no VPC flow log and no S3 access log during bursts.
  - S3 Vectors:
    - Reading `$exists: false` as "matches vectors without the key" is unverified; AWS documents only `$exists: true`.
    - `$ne` and `$nin` on a missing key are undocumented and not offered.
    - Size counting over-estimates, and the total-metadata limit uses 40 KB even on ENHANCED indexes, which allow 100 KB.
  - MINOR-4: with batch sizes of 2 or 3, a refusal that applies to every vector costs about 3 calls per batch before the writer stops. The default of 100 is not affected.
  - MINOR-5: the sts guard misses a role_arn in the [default] profile when AWS_PROFILE is unset. The SDK then fails with its own error; the suite fails rather than skips.
  - Neptune read-only IAM, the KMS conditions and the bulk-load role's S3 read through the gateway endpoint have not been checked live.
  - No pipeline script exists for the sync, upload and LoadRecorder publish steps (BLOCKED-ON infra-engineer), so a human runs them by hand.
  - Git history has not been scanned for secrets.
  MANUAL ACTION REQUIRED:
  - Human: Neptune live verification, following the burst runbook. Steps: sync the export subset (dry run first); run NeptunePrepMain; set up the burst tfvars; terraform plan and check it; apply; back up state;
  upload nodes/ and edges/; open the SSH tunnel; run the bulk load; run the Neptune integration test; check read-only access; destroy; run the post-destroy checks.
  - Evidence that closes it:
    - get-loader-job-status shows LOAD_COMPLETED for both nodes/ and edges/.
    - SCHOLARCHAIN_STORAGE_IT=1 SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1 ... sbt storage/It/test gives 4 passed, 0 skipped.
    - The integration-test role's openCypher CREATE returns AccessDenied, and its MATCH count succeeds.
    - The loader role's MATCH returns AccessDenied.
    - The destroy plan shows 28 to destroy and 0 to add or change; the apply succeeds; the checklist's verification commands return empty.
  - Human: gitleaks history scan.
  - Human (optional): manual advisory lookups for the three remaining UNKNOWN entries.
  BLOCKED-ON OWNER: human (Neptune burst and the gitleaks history scan); infra-engineer (pipeline script for sync, upload and publish; not needed for the burst itself)
  BLOCKED-ON EVIDENCE: The Neptune integration test was skipped in the final run (3 passed, 1 skipped). No Neptune cluster has existed yet. The read-only IAM, KMS and bulk-load S3 paths have only been checked in
  Terraform text and against stub clients.
  NEXT GATE:
  - Before Phase 8 starts:
    - The human commits Phase 7 (code, records and these reports, plus commit.txt) from a clean tree, and sbt check passes on that commit.
    - The Neptune burst is run, its evidence above is recorded in this report, and STATUS is updated to COMPLETE. The alternative is a recorded human decision to defer the Neptune items, with STATUS left
  BLOCKED-ON.
    - The burst stack is destroyed and verified, with nothing left running.
  - Phase 8 must not change modules/storage, infra/terraform or the core storage config contracts until the burst is finished.

