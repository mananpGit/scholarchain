# Runtime Neptune (gated by enable_neptune, default off). COSTS MONEY while it exists.
# Private data subnets only (no route to the internet), 8182 reachable only from the service SG,
# IAM database authentication on, storage encrypted. Distinct names from the neptune-burst stack
# (<name>-neptune), so both can coexist; running both at once doubles the cost.
#
# dev and staging: deletion protection (neptune_deletion_protection, default true) and a final
# snapshot on removal, so turning it off there is a reviewed two-step change. course: no
# protection and no final snapshot, so the live-window gate can be switched off in one reviewed
# plan (the graph is a rebuildable projection of the Phase 6 export; STORAGE-DESIGN.md section 1).

locals {
  neptune_protect = var.environment != "course" && var.neptune_deletion_protection
}

resource "aws_neptune_subnet_group" "this" {
  count = local.neptune_on ? 1 : 0

  name        = "${local.name}-rt-neptune"
  description = "ScholarChain runtime Neptune private data subnets"
  subnet_ids  = aws_subnet.data[*].id
}

resource "aws_neptune_cluster" "this" {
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
