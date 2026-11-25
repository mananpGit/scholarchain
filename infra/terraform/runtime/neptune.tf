# Runtime Neptune (gated by enable_neptune, default off). COSTS MONEY while it exists.
# Private data subnets only (no route to the internet), 8182 reachable only from the service SG
# and, while enable_neptune_loader_host is true, the loader-host SG (neptune_loader_host.tf),
# IAM database authentication on, storage encrypted. Distinct names from the neptune-burst stack
# (<name>-neptune), so both can coexist; running both at once doubles the cost.
#
# dev and staging: deletion protection (neptune_deletion_protection, default true), so turning
# Neptune off there is a reviewed two-step change: first neptune_deletion_protection = false,
# then enable_neptune = false. The first step also sets skip_final_snapshot = true and
# backup_retention_period = 1 (both follow local.neptune_protect below), so the removal in the
# second step takes NO final snapshot. That is intended (human decision, Phase 15): the graph is
# rebuilt from the bulk-load files under the load-source prefix, not restored from a snapshot.
# A final snapshot would be taken only if the cluster were destroyed while still protected, which
# deletion protection prevents. course: no protection and no final snapshot, so the live-window
# gate can be switched off in one reviewed plan (the graph is a rebuildable projection of the
# Phase 6 export; STORAGE-DESIGN.md section 1).

locals {
  neptune_protect = var.environment != "course" && var.neptune_deletion_protection
}

resource "aws_neptune_subnet_group" "this" {
  count = local.neptune_on ? 1 : 0

  name        = "${local.name}-rt-neptune"
  description = "ScholarChain runtime Neptune private data subnets"
  subnet_ids  = aws_subnet.data[*].id
}

# ACCEPTED RISK, human decision Phase 15 (trivy AWS-0075; README "Accepted risks"): no audit
# log export (enable_cloudwatch_logs_exports = ["audit"] is not set). Reasons: CloudWatch Logs
# ingestion and storage cost for audit logs; a short-lived cluster (one same-day window, torn down
# with no final snapshot); public data only (CC0 and Crossref metadata facts,
# datasets/dataset-manifest.yaml); IAM database authentication is on (below), so every data-plane
# caller must be an authenticated IAM principal, although without this export those calls are not
# recorded (whether CloudTrail records neptune-db data-plane calls is UNVERIFIED). Session Manager
# session logging is not configured either (human decision, review finding 3), so nothing records
# what is done on the loader host: loader start, cancel and query actions are visible only as
# StartSession events in CloudTrail; whether loader data-plane calls are logged elsewhere is
# UNVERIFIED. No WriteDataViaQuery or DeleteDataViaQuery in this stack; bulk-load jobs
# (StartLoaderJob) are the only write path granted here. The service task role holds read actions
# only (iam.tf, openCypher ReadDataViaQuery and GetQueryStatus); loader-job actions are granted to
# the loader host role (neptune_loader_host.tf) and, only where neptune_loader_grant is true (the
# default), to the storage-loader role (iam.tf). In dev neptune_loader_grant = false (human
# decision, Phase 15), so the loader host role is the only loader-job holder there; its
# CancelLoaderJob can also cancel a load another principal started (availability and integrity).
# Account administrators with neptune-db:* sit outside this stack. 8182 is reachable only from the
# service and loader-host security groups. Revisit before any non-public data or a long-lived
# cluster.
resource "aws_neptune_cluster" "this" {
  #checkov:skip=CKV_AWS_101:Accepted risk (Phase 15; trivy AWS-0075; README "Accepted risks"; comment above). No audit log export: log cost; one same-day window, no final snapshot; public data only; IAM database auth on; no Session Manager session logging either, so host actions show only as StartSession events in CloudTrail; service role read-only; no WriteDataViaQuery or DeleteDataViaQuery, bulk-load jobs are the only write path, held in dev only by the loader host role (neptune_loader_grant = false); 8182 only from the service and loader-host groups. Revisit before non-public data or a long-lived cluster.
  count = local.neptune_on ? 1 : 0

  cluster_identifier = "${local.name}-rt-neptune"
  engine             = "neptune"
  engine_version     = var.neptune_engine_version
  port               = 8182

  neptune_subnet_group_name = aws_neptune_subnet_group.this[0].name
  vpc_security_group_ids    = [aws_security_group.neptune.id]

  iam_database_authentication_enabled = true
  iam_roles                           = [aws_iam_role.neptune_load[0].arn]

  storage_encrypted = true
  kms_key_arn       = var.storage_kms_key_arn

  backup_retention_period = local.neptune_protect ? 7 : 1
  copy_tags_to_snapshot   = true
  deletion_protection     = local.neptune_protect
  skip_final_snapshot     = !local.neptune_protect
  # Unique per cluster (review N8): the creation-plan timestamp is fixed into state at create and
  # then ignored, so a later re-creation cannot collide with an earlier final snapshot and no
  # plan shows a perpetual diff.
  final_snapshot_identifier = local.neptune_protect ? "${local.name}-rt-neptune-final-${formatdate("YYYYMMDDhhmmss", plantimestamp())}" : null
  apply_immediately         = true

  lifecycle {
    ignore_changes = [final_snapshot_identifier]
  }

  depends_on = [aws_iam_role_policy.neptune_load]
}

resource "aws_neptune_cluster_instance" "primary" {
  count = local.neptune_on ? 1 : 0

  identifier                 = "${local.name}-rt-neptune-1"
  cluster_identifier         = aws_neptune_cluster.this[0].id
  engine                     = "neptune"
  instance_class             = var.neptune_instance_class
  publicly_accessible        = false
  apply_immediately          = true
  auto_minor_version_upgrade = true
}
