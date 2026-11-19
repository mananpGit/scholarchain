STATUS: BLOCKED-ON. The storage stack was applied by the human and verified. The neptune-burst stack has not been planned or applied with real values yet, and its IAM, KMS and network paths are unverified live.
  OWNER: infra-engineer
  WORK ORDER: Phase 7 Terraform.
  - A persistent storage stack: KMS, artifact bucket, six DynamoDB tables, S3 Vectors bucket and five indexes, runtime, loader and integration-test roles, and a budget.
  - A create/load/test/destroy Neptune burst stack: VPC with an S3 gateway endpoint and no NAT, Neptune db.t4g.medium, bulk-load role, inline Neptune policies on the storage roles, and an SSH bastion locked to one
  CIDR.
  - Cleanup checklists.
  - Agents never run apply or destroy.
  FILES CREATED: 
  - storage stack: infra/terraform/storage/{budgets,dynamodb,iam,kms,outputs,providers,s3,s3vectors,variables,versions}.tf; infra/terraform/storage/terraform.tfvars.example;
  infra/terraform/storage/.terraform.lock.hcl
  - burst stack: infra/terraform/neptune-burst/{bastion,iam,neptune,network,outputs,providers,variables,versions}.tf; infra/terraform/neptune-burst/terraform.tfvars.example;
  infra/terraform/neptune-burst/.terraform.lock.hcl
  - cleanup: infra/scripts/cleanup/neptune-burst-destroy-checklist.md; infra/scripts/cleanup/storage-teardown-checklist.md
  FILES MODIFIED: none
  COMMANDS RUN:
  - Agent: 
    - terraform fmt
    - terraform init (including a temporary init -upgrade probe that chose provider 6.73.0)
    - terraform providers schema -json
    - terraform providers lock
    - terraform validate
    - aws-docs and Terraform registry lookups
    - no plan or apply with credentials
  - Human:
    - trivy config on infra/terraform
    - in infra/terraform/storage: terraform init; terraform plan -var-file=local.secret.tfvars -out=storage.tfplan; terraform apply storage.tfplan; terraform plan -var-file=local.secret.tfvars -detailed-exitcode;
  copy of terraform.tfstate to a backup
    - read-only post-apply checks: aws s3vectors get-vector-bucket and get-index (x5); aws dynamodb describe-table, describe-continuous-backups, describe-time-to-live, and scan --select COUNT; aws s3api
  get-bucket-versioning, get-public-access-block, get-bucket-encryption, get-bucket-lifecycle-configuration
  TEST RESULTS: none (Terraform has no unit tests). See VALIDATION RESULTS.
  VALIDATION RESULTS:
  - Human, storage stack:
    - plan: 28 to add, 0 to change, 0 to destroy.
    - Apply succeeded, and a second plan showed "No changes". State backed up.
  - Human, post-apply: 
    - Vector bucket and 5 indexes ENHANCED, float32, 1024, cosine, KMS-encrypted, 7 non-filterable keys.
    - ResearcherMetricCache count 0.
    - Artifact bucket versioned, public access blocked, SSE-KMS, 4 lifecycle rules.
  - Human, trivy config: 3 findings (2 MEDIUM, 1 LOW), all logging or audit (Neptune audit logs, VPC flow logs, S3 access logging), accepted for cost. Nothing on IAM, ports, public access or encryption.
  - Human: the live integration suite passed for S3, DynamoDB and S3 Vectors under the integration-test role. This confirms that role's grants on the run-ledger and artifact-registry tables, logs/storage-it/, the
  vector indexes and the KMS key through those services.
  - code-reviewer APPROVE after M1 (the integration suite deleted S3 objects without permission; now no s3:DeleteObject and a 1-day lifecycle rule on logs/storage-it/), m1–m11 and N1 (narrower integration DynamoDB
  grant).
  ASSUMPTIONS:
  - Region us-east-2, with the AWS provider pinned to 6.73.0.
  - Index mode comes from the vector bucket's default, which is ENHANCED for buckets created on or after 2026-09-30; the provider has no index-mode argument. Confirmed after apply.
  - Local state on the human's machine, git-ignored and backed up by the human.
  - The Phase 6 bucket is referenced by name only and never managed. 
  RISKS:
  - Accepted trivy findings: no Neptune audit logs, VPC flow logs or S3 access logs.
  - Burst stack unverified live:
    - Neptune IAM data actions: ReadDataViaQuery restricted to openCypher, and the loader-job actions.
    - The bulk-load role's kms:Decrypt and its S3 read through the gateway endpoint's prefix condition.
    - The bastion security group and admin_cidr.
  - Neptune costs money while it exists. The burst is designed to be destroyed straight after the test.
  - The vector indexes have prevent_destroy, and the tables have deletion protection, so a storage teardown needs a reviewed code change first.
  MANUAL ACTION REQUIRED:
  - Human: burst stack. Steps: write local.secret.tfvars from the example; terraform plan -out and check it (28 to add, no NAT, SSH only from the /32, Neptune 8182 only from the bastion security group, no write or
  delete data actions); apply; back up state; bulk load and tests; then destroy following infra/scripts/cleanup/neptune-burst-destroy-checklist.md.
  - Evidence that closes it: the loader status is LOAD_COMPLETED (this proves the bulk-load role's KMS and S3 path); the integration-test role's write attempt returns AccessDenied; the destroy plan shows 28 to
  destroy and 0 to add or change; the apply succeeds; the checklist's post-destroy commands return empty.
  BLOCKED-ON OWNER: human (burst apply, test and destroy)
  BLOCKED-ON EVIDENCE: No burst plan or apply with real values exists yet. The Neptune, KMS-condition and gateway-endpoint paths have only been checked by validate and review.
  NEXT GATE: The burst is destroyed and its post-destroy checks return empty before Phase 8 starts. The storage stack stays up.

