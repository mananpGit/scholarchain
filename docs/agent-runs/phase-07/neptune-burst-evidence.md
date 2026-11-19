# Phase 7 Neptune burst evidence (human-run)

Run by the human with the AWS CLI, Terraform and sbt. Account IDs, endpoints and IP addresses are left out.
Raw output is kept outside the repo.

## Prepared load files
- NeptunePrepMain on the synced Round 4 subset (393 Parquet files, 1.3 GB): 10 files, 68,440 rows, 0 rejected, 104 seeds
  (79 benchmark, 25 top-metric:degree). Git commit used: 48c1691d9743cca50606dd6aa1e8a9d19e3dee6f.
- Nodes: 1,417 researchers, 11,803 works, 1,056 venues, 129 topics, 59 institutions (14,464 total).
- Edges: 17,763 COAUTHORED_WITH, 24,003 AUTHORED, 104 AFFILIATED_WITH, 11,845 PUBLISHED_IN, 261 HAS_TOPIC (53,976 total).
- Local check: no edge refers to a node missing from the node files (all 10 start/end checks returned 0).
- AFFILIATED_WITH and HAS_TOPIC are sparse because the Phase 6 export holds that few rows for this subset.

## Burst stack
- terraform plan: 28 to add, 0 to change, 0 to destroy. Checked: no NAT gateway or Elastic IP, SSH from one /32 only,
  8182 only from the bastion security group, IMDSv2 required, Neptune not publicly accessible, IAM auth on,
  bulk-load role read-only on graph/neptune-load/ with KMS decrypt on the storage key, no write or delete data actions.
- Cluster identifier scholarchain-dev-neptune, db.t4g.medium.

## Bulk load (aws neptunedata start-loader-job, openCypher)
- Nodes job 7ad785e7-764b-4909-bdb0-bbbe5d634593: LOAD_COMPLETED, 26 s, totalRecords 146,634, duplicates 0,
  parsingErrors 0, datatypeMismatchErrors 0, insertErrors 0.
- Edges job 9ddf5122-f213-4ddf-adb5-0909377b8de9: LOAD_COMPLETED, 50 s, totalRecords 285,956, duplicates 0,
  parsingErrors 0, datatypeMismatchErrors 0, insertErrors 0.
- This verifies the bulk-load role's S3 read, the KMS condition and the S3 gateway endpoint policy.

## Integration test (SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1, role scholarchain-it, through an SSH tunnel)
- BoundedAwsIntegrationSuite: 0 failed, 0 ignored, 4 total (sbt: Passed: Total 4, Failed 0, Errors 0, Passed 4).

## Read-only checks
- MATCH (n) RETURN count(n) as scholarchain-it: n = 14464 (equals the node rows loaded).
- CREATE (p:WriteProbe ...) as scholarchain-it: AccessDeniedException.
- MATCH (n) RETURN count(n) as scholarchain-loader: AccessDeniedException.

## Destroy
- /etc/hosts line removed (9 standard lines remain) and the tunnel closed.
- terraform plan -destroy: 0 to add, 0 to change, 28 to destroy (burst resources and the 3 inline policies on the
  storage roles; no storage-stack resources). Apply: Destroy complete, 28 destroyed.
- After destroy: no Neptune clusters; no instances or VPCs tagged Stack=neptune-burst; the bastion instance is
  terminated; its volume, the S3 gateway endpoint and the security group return NotFound; the bulk-load role returns
  NoSuchEntity. The tag search listed those resources for a few minutes after the destroy (index lag), and each one
  was then confirmed gone directly.
- The imported EC2 key pair scholarchain-bastion was deleted, with the local key files.
- Post-destroy checks from the cleanup checklist: the three storage roles each have only their own inline policy (storage-runtime,
  storage-loader, storage-integration-test) and no neptune-burst policy; no Neptune cluster snapshots; no Neptune subnet groups; no Elastic IP addresses.
- Cluster up for about 55 minutes.