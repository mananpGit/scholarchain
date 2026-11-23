# Persistent storage stack: human-only teardown checklist (project end)

Owner: infra-engineer. **Every step that changes anything is run only by a human**, outside
Claude Code, against a plan the human has reviewed. No agent runs them. This procedure
**deletes data**: the run ledger, artifact registry, evidence bundles, query sessions, caches,
every vector, and every object version in the artifact bucket. The verification commands in
section 6 are read-only.

Stack: `infra/terraform/storage/` (KMS key and alias, artifact bucket and its six
sub-resources, six DynamoDB tables, the S3 Vectors bucket and five indexes, three roles with
their inline policies, and the optional budget). Plan count: 28 resources, or 27 without the
budget. The Phase 6 bucket is **not** part of this stack and must never appear in any plan
below.

Replace `<env>` with `dev` or `staging`, and `<profile>` with your admin profile. Region is
`us-east-2`.

## 1. Preconditions

1. The burst stack is already destroyed, and its post-destroy verification passed
   (`infra/scripts/cleanup/neptune-burst-destroy-checklist.md`). Burst first, storage last,
   always.
   The same holds for every runtime stack workspace (`infra/terraform/runtime`, Phase 12): its
   QueryAudit table, secrets, ECR repository, EMR bucket, runtime Neptune cluster and A5 test
   index are encrypted with, or stored under, the storage CMK and vector bucket, and it attaches
   inline policies to the storage integration-test and loader roles. Remove each runtime
   environment first (`infra/scripts/cleanup/cleanup.sh`), then this stack.
2. Anything worth keeping (reports, run manifests, provenance) has been copied out by the
   human. Nothing in this stack is recoverable after step 4: no final snapshot or backup is
   kept, and PITR backups are deleted with their tables.

## 2. Reviewed change that removes the guards

The guards are deliberate, so removing them is a code change. Ask the orchestrator to route it
to infra-engineer, review it, and merge it. The change:

- sets `dynamodb_deletion_protection = false` by changing the variable's **default in
  `infra/terraform/storage/variables.tf`**, in the reviewed code. Do **not** override it in the
  uncommitted `local.secret.tfvars` or with `-var`: that would skip the review this step
  exists for. Before planning, confirm that neither the tfvars file nor the command line sets
  `dynamodb_deletion_protection`;
- removes `lifecycle { prevent_destroy = true }` from `aws_s3vectors_index.this` in
  `s3vectors.tf`;
- sets `force_destroy = true` on `aws_s3_bucket.artifacts` and on
  `aws_s3vectors_vector_bucket.this`. With versioning on, a non-empty bucket cannot be deleted
  otherwise. `force_destroy` lets Terraform delete every object version and delete marker
  during the destroy, so the bucket is never emptied by an ad-hoc command.

Then apply the change as an **update only**:

```
cd infra/terraform/storage
AWS_PROFILE=<profile> terraform plan -var-file=local.secret.tfvars -out=storage-unguard.tfplan
# Review: 0 to add, 0 to destroy. In-place updates only: deletion_protection_enabled on the
# six tables, force_destroy on the two buckets.
AWS_PROFILE=<profile> terraform apply storage-unguard.tfplan
```

## 3. Destroy plan review

```
AWS_PROFILE=<profile> terraform plan -destroy -var-file=local.secret.tfvars -out=storage-destroy.tfplan
```

Check the plan:

- 28 to destroy (27 without the budget), 0 to add or change.
- It lists the six `aws_dynamodb_table.this[...]`, the five `aws_s3vectors_index.this[...]`,
  `aws_s3vectors_vector_bucket.this`, `aws_s3_bucket.artifacts` and its sub-resources,
  `aws_kms_key.storage` and its alias, the three roles and their policies, and the budget.
- **Stop if** anything names the Phase 6 bucket, or if any `neptune-burst` resource is still
  present (go back to section 1).

## 4. Destroy (human only)

```
AWS_PROFILE=<profile> terraform apply storage-destroy.tfplan
```

## 5. KMS key deletion window

`aws_kms_key.storage` is not deleted at once. It enters `PendingDeletion` for
`deletion_window_in_days = 30`. During that window:

- the key cannot be used;
- the deletion can be cancelled by the human if something still needs it (for example,
  ciphertext that was overlooked). Cancelling is a human-only KMS operation; agents never run
  it;
- after the window the key, and anything still encrypted under it, is unrecoverable.

## 6. Post-teardown verification (read-only)

Each command should return an empty list, a not-found error, or the stated state.

```
aws dynamodb list-tables --region us-east-2 --query "TableNames[?starts_with(@, 'scholarchain-<env>-')]"
aws s3api head-bucket --bucket <artifact-bucket-name>                       # expect 404 / Not Found
aws s3vectors list-vector-buckets --region us-east-2 --query "vectorBuckets[].vectorBucketName"
aws kms describe-key --region us-east-2 --key-id <storage-kms-key-arn> --query 'KeyMetadata.[KeyState,DeletionDate]'   # expect PendingDeletion
aws kms list-aliases --region us-east-2 --query "Aliases[?AliasName=='alias/scholarchain-<env>-storage']"
aws iam get-role --role-name scholarchain-<env>-storage-runtime             # expect NoSuchEntity
aws iam get-role --role-name scholarchain-<env>-storage-loader              # expect NoSuchEntity
aws iam get-role --role-name scholarchain-<env>-storage-integration-test    # expect NoSuchEntity
aws budgets describe-budgets --account-id <account-id> --query "Budgets[?BudgetName=='scholarchain-<env>-monthly-cost']"
aws resourcegroupstaggingapi get-resources --region us-east-2 --tag-filters Key=Stack,Values=storage --query 'ResourceTagMappingList[].ResourceARN'
```

The tagging API may list recently deleted ARNs for a while. Confirm each with the service's
describe command before treating it as a leftover. Leftovers are removed through Terraform,
never by hand. Report them to the orchestrator.

## 7. Billing check

A few days later, confirm in Cost Explorer that DynamoDB, S3, S3 Vectors, and KMS charges for
the project have stopped. Whether a key pending deletion still incurs the monthly key fee is
unverified here, so check the KMS line in the bill.
