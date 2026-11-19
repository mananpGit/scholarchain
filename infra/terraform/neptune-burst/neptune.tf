# Neptune, provisioned db.t4g.medium on Standard storage, IAM database authentication on.
# Burst lifecycle: deletion protection off, no final snapshot, minimum backup retention (1 day),
# so `terraform destroy` (human-run) removes it cleanly.

resource "aws_neptune_subnet_group" "this" {
  name        = "${local.name}-neptune"
  description = "ScholarChain Neptune burst private subnets"
  subnet_ids  = aws_subnet.private[*].id
}

resource "aws_neptune_cluster" "this" {
  cluster_identifier = "${local.name}-neptune"
  engine             = "neptune"
  engine_version     = var.neptune_engine_version
  port               = 8182

  neptune_subnet_group_name = aws_neptune_subnet_group.this.name
  vpc_security_group_ids    = [aws_security_group.neptune.id]

  iam_database_authentication_enabled = true
  iam_roles                           = [aws_iam_role.bulk_load.arn]

  storage_encrypted = true
  kms_key_arn       = var.neptune_kms_key_arn
  # storage_type is deliberately unset: Standard is Neptune's default storage configuration,
  # and leaving it unset avoids a perpetual diff if the API reports it as empty. Verify after
  # apply with the read-only `aws neptune describe-db-clusters` (StorageType standard or absent).

  backup_retention_period = 1
  copy_tags_to_snapshot   = true
  deletion_protection     = false
  skip_final_snapshot     = true
  apply_immediately       = true

  # The bulk-load role must exist with its policy before Neptune assumes it.
  depends_on = [aws_iam_role_policy.bulk_load]
}

resource "aws_neptune_cluster_instance" "primary" {
  identifier                 = "${local.name}-neptune-1"
  cluster_identifier         = aws_neptune_cluster.this.id
  engine                     = "neptune"
  instance_class             = var.neptune_instance_class
  publicly_accessible        = false
  apply_immediately          = true
  auto_minor_version_upgrade = true
}
