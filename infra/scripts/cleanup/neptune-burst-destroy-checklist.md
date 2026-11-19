# Neptune burst: human-run destroy checklist and post-destroy verification

Owner: infra-engineer. The steps that change anything are run **only by a human**, outside
Claude Code, against a plan the human has reviewed. No agent runs them. The verification
commands at the end are read-only.

Stack: `infra/terraform/neptune-burst/` (Neptune cluster and instance, subnet group, burst VPC,
subnets, route tables, internet gateway, S3 gateway endpoint, bastion and security groups, the
bulk-load role, and inline `neptune-burst-*` policies on the three persistent storage roles).
The persistent `infra/terraform/storage/` stack is **not** touched by this procedure.

Replace `<env>` with `dev` or `staging`, and `<profile>` with your admin profile. Region is
`us-east-2`.

**Ordering.** Always destroy the burst stack **before** the storage stack. The burst stack
looks up the storage roles by name and attaches inline policies to them, and its bulk-load
role reads the storage bucket and key. Destroying storage first would leave the burst with
dangling references. The storage teardown is a separate, rarer procedure:
`infra/scripts/cleanup/storage-teardown-checklist.md`.

## 1. Before destroying

1. Confirm no bulk-load job is running. Through the SSH tunnel, with loader-role credentials:
   `aws neptunedata list-loader-jobs --endpoint-url https://<cluster-host>:8182 --region us-east-2`
   and `get-loader-job-status` for any listed ID. Wait for terminal states.
2. Confirm nothing in the burst holds data you need. The graph is a rebuildable projection of
   the Phase 6 export (STORAGE-DESIGN.md section 1), and the load files stay in the artifact
   bucket under `graph/neptune-load/`. The stack takes **no final snapshot**, and its
   automated backups are deleted with the cluster.
3. Close the SSH tunnel.

## 2. Destroy (human only)

```
cd infra/terraform/neptune-burst
AWS_PROFILE=<profile> terraform plan -destroy -var-file=local.secret.tfvars -out=neptune-burst-destroy.tfplan
AWS_PROFILE=<profile> terraform apply neptune-burst-destroy.tfplan
```

Review the destroy plan before applying:

- Expect 28 resources to destroy and 0 to add or change. That is every resource of this
  stack, and nothing else.
- **Expected and correct:** three `aws_iam_role_policy` destroys,
  `runtime_neptune_read`, `integration_neptune_read` and `loader_neptune_load`. These are the
  burst-owned inline policies named `neptune-burst-read` and `neptune-burst-load-operator` on
  the persistent roles `scholarchain-<env>-storage-runtime`, `-storage-integration-test` and
  `-storage-loader`. Only the inline policies go. The roles themselves are `data` sources here
  and are **not** destroyed.
- **Stop if** the plan lists any `aws_iam_role` other than `bulk_load`, any DynamoDB table, S3
  bucket, S3 Vectors resource or KMS key, or anything naming the Phase 6 bucket. Those belong
  to the storage stack or to nobody, and their presence means the wrong directory or state.

Expect 25 to 30 minutes, mostly for the Neptune instance and cluster.

## 3. Post-destroy verification (read-only)

Each command should return an empty list or a not-found error.

```
aws neptune describe-db-clusters --region us-east-2 --filters Name=db-cluster-id,Values=scholarchain-<env>-neptune --query 'DBClusters[].DBClusterIdentifier'
aws neptune describe-db-instances --region us-east-2 --filters Name=db-cluster-id,Values=scholarchain-<env>-neptune --query 'DBInstances[].DBInstanceIdentifier'
aws neptune describe-db-cluster-snapshots --region us-east-2 --db-cluster-identifier scholarchain-<env>-neptune --query 'DBClusterSnapshots[].DBClusterSnapshotIdentifier'
aws neptune describe-db-subnet-groups --region us-east-2 --db-subnet-group-name scholarchain-<env>-neptune
aws ec2 describe-instances --region us-east-2 --filters Name=tag:Stack,Values=neptune-burst Name=instance-state-name,Values=pending,running,stopping,stopped --query 'Reservations[].Instances[].InstanceId'
aws ec2 describe-vpcs --region us-east-2 --filters Name=tag:Stack,Values=neptune-burst --query 'Vpcs[].VpcId'
aws ec2 describe-vpc-endpoints --region us-east-2 --filters Name=tag:Stack,Values=neptune-burst --query 'VpcEndpoints[].VpcEndpointId'
aws ec2 describe-addresses --region us-east-2 --query 'Addresses[?AssociationId==null].PublicIp'
aws ec2 describe-volumes --region us-east-2 --filters Name=tag:Stack,Values=neptune-burst --query 'Volumes[].VolumeId'
aws iam get-role --role-name scholarchain-<env>-neptune-bulk-load
aws iam list-role-policies --role-name scholarchain-<env>-storage-runtime
aws iam list-role-policies --role-name scholarchain-<env>-storage-loader
aws iam list-role-policies --role-name scholarchain-<env>-storage-integration-test
aws resourcegroupstaggingapi get-resources --region us-east-2 --tag-filters Key=Stack,Values=neptune-burst --query 'ResourceTagMappingList[].ResourceARN'
```

Expected:

- The first three Neptune commands list nothing. Automated cluster snapshots are deleted with
  the cluster, and no manual snapshot is ever taken.
- `get-role` for the bulk-load role returns `NoSuchEntity`.
- Each `list-role-policies` lists only that role's storage-stack policy (`storage-runtime`,
  `storage-loader`, or `storage-integration-test`). `neptune-burst-read` and
  `neptune-burst-load-operator` are gone.
- The tagging API may list recently deleted ARNs for a while. Confirm any it lists with the
  service's describe command before treating it as a leftover.

## 4. Billing check

A day later, check Cost Explorer (or the budget e-mail) for Neptune instance hours. They should
stop at the destroy time. Report any leftover to the orchestrator. Do not delete by hand:
leftovers are removed through Terraform.
