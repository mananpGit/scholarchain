# Bounded EMR cluster for the Hadoop + Spark pipeline (gated by enable_emr, default off).
# COSTS MONEY while it exists; creating it is an expensive scale change that the human approves
# before apply (docs/agents.md section 4). Terraform only creates the cluster. Submitting steps
# (aws emr add-steps, the Step Functions execution, emr-hadoop-smoke.sh --mode submit) is
# human-only, outside Claude Code.
#
# Bounds and failure handling:
#   - primary: 1 On-Demand node; core: 1 On-Demand node (HDFS and YARN application masters
#     live only on On-Demand capacity, via the EMR 7 ON_DEMAND node label);
#   - task: a Spot fleet of diversified types, 0 units at start, at most emr_max_task_spot_units,
#     price-capacity-optimized; if Spot is not provisioned within 10 minutes the fleet switches
#     to On-Demand, capped by emr_ondemand_fallback_units in the managed scaling policy;
#   - losing a Spot node loses only executors: Spark decommissioning, task retries and MapReduce
#     attempt retries are raised below, and the AM never runs on Spot;
#   - managed scaling cannot exceed 2 + max(task spot, on-demand fallback) units;
#   - auto-termination after emr_idle_timeout_seconds idle; no termination protection, so an
#     idle cluster always goes away; steps use ActionOnFailure=CONTINUE (state machine).
#   - logs to the EMR work bucket, expired by lifecycle.
#   - EMR auto-termination removes the cluster outside Terraform. The next plan with enable_emr
#     still true would CREATE A NEW CLUSTER; set enable_emr = false after a run.

# ------------------------------------------------------------------ EMR work bucket

# Gated separately (create_emr_bucket) so that turning EMR off keeps the logs and run outputs:
# the bucket is never emptied or removed by a gate change, only by the course cleanup.
locals {
  emr_bucket_on   = var.create_emr_bucket
  emr_bucket_name = "${local.name}-emr-${local.account_id}"
  emr_bucket_arn  = "arn:${local.partition}:s3:::${local.emr_bucket_name}"
}

resource "aws_s3_bucket" "emr" {
  #checkov:skip=CKV_AWS_144:EMR work bucket is gated (create_emr_bucket=false) and EMR is deferred; logs and smoke outputs are rebuildable, no cross-region replica needed.
  #checkov:skip=CKV_AWS_18:EMR work bucket is gated and deferred; access logging would need a separate log bucket for a bucket that does not exist yet.
  #checkov:skip=CKV2_AWS_62:EMR work bucket is gated and deferred; nothing consumes object-created events.
  count = local.emr_bucket_on ? 1 : 0

  bucket        = local.emr_bucket_name
  force_destroy = local.cleanup
}

resource "aws_s3_bucket_ownership_controls" "emr" {
  count  = local.emr_bucket_on ? 1 : 0
  bucket = aws_s3_bucket.emr[0].id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_public_access_block" "emr" {
  count  = local.emr_bucket_on ? 1 : 0
  bucket = aws_s3_bucket.emr[0].id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_versioning" "emr" {
  count  = local.emr_bucket_on ? 1 : 0
  bucket = aws_s3_bucket.emr[0].id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "emr" {
  count  = local.emr_bucket_on ? 1 : 0
  bucket = aws_s3_bucket.emr[0].id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.storage_kms_key_arn
    }
    bucket_key_enabled = true
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "emr" {
  count  = local.emr_bucket_on ? 1 : 0
  bucket = aws_s3_bucket.emr[0].id

  depends_on = [aws_s3_bucket_versioning.emr]

  rule {
    id     = "expire-logs"
    status = "Enabled"
    filter {
      prefix = "logs/"
    }
    expiration {
      days = var.log_retention_days
    }
  }

  rule {
    id     = "noncurrent-and-multipart"
    status = "Enabled"
    filter {}
    noncurrent_version_expiration {
      noncurrent_days = 7
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

data "aws_iam_policy_document" "emr_bucket" {
  count = local.emr_bucket_on ? 1 : 0

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.emr[0].arn, "${aws_s3_bucket.emr[0].arn}/*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }

  # Defence in depth for review S3 and F1: the EMR node role can never write or delete what
  # nodes execute or trust, whatever its IAM policy says: the bootstrap script, the pipeline
  # jars, and emr-hadoop-smoke.sh's uploads (step jar under artifacts/, dataset manifest under
  # manifests/, verified inputs under inputs/ and allowlisted-inputs/). Matched by
  # aws:PrincipalArn so the bucket policy is valid while the role does not exist (EMR off).
  statement {
    sid     = "DenyNodeWritesToExecutables"
    effect  = "Deny"
    actions = ["s3:PutObject", "s3:DeleteObject", "s3:DeleteObjectVersion"]
    resources = [
      "${aws_s3_bucket.emr[0].arn}/bootstrap/*",
      "${aws_s3_bucket.emr[0].arn}/jars/*",
      "${aws_s3_bucket.emr[0].arn}/smoke/*/artifacts/*",
      "${aws_s3_bucket.emr[0].arn}/smoke/*/manifests/*",
      "${aws_s3_bucket.emr[0].arn}/smoke/*/inputs/*",
      "${aws_s3_bucket.emr[0].arn}/smoke/allowlisted-inputs/*",
    ]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnLike"
      variable = "aws:PrincipalArn"
      values   = ["arn:${local.partition}:iam::${local.account_id}:role/${local.name}-emr-instance"]
    }
  }
}

resource "aws_s3_bucket_policy" "emr" {
  count  = local.emr_bucket_on ? 1 : 0
  bucket = aws_s3_bucket.emr[0].id
  policy = data.aws_iam_policy_document.emr_bucket[0].json

  depends_on = [aws_s3_bucket_public_access_block.emr]
}

resource "aws_s3_object" "emr_bootstrap" {
  count = local.emr_bucket_on ? 1 : 0

  bucket = aws_s3_bucket.emr[0].id
  key    = "bootstrap/emr-bootstrap.sh"
  source = "${path.module}/files/emr-bootstrap.sh"
  etag   = filemd5("${path.module}/files/emr-bootstrap.sh")
}

# ------------------------------------------------------------------ security configuration

resource "aws_emr_security_configuration" "this" {
  count = local.emr_on ? 1 : 0

  name = "${local.name}-emr"
  configuration = jsonencode({
    EncryptionConfiguration = {
      EnableInTransitEncryption = false
      EnableAtRestEncryption    = true
      AtRestEncryptionConfiguration = {
        S3EncryptionConfiguration = {
          EncryptionMode = "SSE-KMS"
          AwsKmsKey      = var.storage_kms_key_arn
        }
        LocalDiskEncryptionConfiguration = {
          EncryptionKeyProviderType = "AwsKms"
          AwsKmsKey                 = aws_kms_key.emr[0].arn
          EnableEbsEncryption       = true
        }
      }
    }
  })
}

# ------------------------------------------------------------------ cluster

resource "aws_emr_cluster" "this" {
  count = local.emr_on ? 1 : 0

  name          = "${local.name}-pipeline"
  release_label = var.emr_release_label
  applications  = ["Hadoop", "Spark"]
  service_role  = aws_iam_role.emr_service[0].arn
  log_uri       = "s3://${local.emr_bucket_name}/logs/"

  security_configuration            = aws_emr_security_configuration.this[0].name
  termination_protection            = false
  keep_job_flow_alive_when_no_steps = true
  scale_down_behavior               = "TERMINATE_AT_TASK_COMPLETION"
  ebs_root_volume_size              = 32

  auto_termination_policy {
    idle_timeout = var.emr_idle_timeout_seconds
  }

  ec2_attributes {
    subnet_ids                        = aws_subnet.app[*].id
    instance_profile                  = aws_iam_instance_profile.emr_instance[0].arn
    emr_managed_master_security_group = aws_security_group.emr_primary[0].id
    emr_managed_slave_security_group  = aws_security_group.emr_core[0].id
    service_access_security_group     = aws_security_group.emr_service_access[0].id
  }

  master_instance_fleet {
    name                      = "primary"
    target_on_demand_capacity = 1

    instance_type_configs {
      instance_type = var.emr_instance_type
    }
  }

  core_instance_fleet {
    name                      = "core"
    target_on_demand_capacity = 1

    instance_type_configs {
      instance_type     = var.emr_instance_type
      weighted_capacity = 1

      ebs_config {
        size                 = 64
        type                 = "gp3"
        volumes_per_instance = 1
      }
    }
  }

  bootstrap_action {
    name = "scholarchain-node-provenance"
    path = "s3://${local.emr_bucket_name}/bootstrap/emr-bootstrap.sh"
    args = [var.environment, var.image_tag == "" ? "unset" : var.image_tag]
  }

  configurations_json = jsonencode([
    {
      # EMR 7.x: application masters only on On-Demand nodes (emr-master-core-task-nodes.html).
      Classification = "yarn-site"
      Properties = {
        "yarn.node-labels.enabled"                          = "true"
        "yarn.node-labels.am.default-node-label-expression" = "ON_DEMAND"
      }
    },
    {
      Classification = "spark-defaults"
      Properties = {
        "spark.decommission.enabled" = "true"
        "spark.task.maxFailures"     = "8"
        "spark.yarn.maxAppAttempts"  = "2"
      }
    },
    {
      Classification = "mapred-site"
      Properties = {
        "mapreduce.map.maxattempts"    = "4"
        "mapreduce.reduce.maxattempts" = "4"
      }
    },
  ])

  lifecycle {
    precondition {
      condition     = var.enable_nat
      error_message = "enable_emr needs enable_nat: EMR nodes in private subnets reach the EMR control plane through NAT."
    }

    precondition {
      condition     = var.create_emr_bucket
      error_message = "enable_emr needs create_emr_bucket = true (logs, bootstrap script, smoke runs)."
    }
  }

  depends_on = [
    aws_iam_role_policy_attachment.emr_service,
    aws_iam_role_policy.emr_service_pass,
    aws_iam_role_policy.emr_instance,
    aws_s3_bucket_policy.emr,
    aws_s3_object.emr_bootstrap,
    # Review F3a: the nodes have no egress until these exist (the provider strips the default
    # allow-all rule), and EMR must find our 8443/9443 rules in place rather than race them.
    aws_vpc_security_group_egress_rule.emr_intra_cluster,
    aws_vpc_security_group_egress_rule.emr_https,
    aws_vpc_security_group_egress_rule.emr_service_access,
    aws_vpc_security_group_egress_rule.emr_primary_to_service_access,
    aws_vpc_security_group_ingress_rule.emr_service_access_from_primary,
    aws_kms_key.emr,
  ]
}

# Spot task fleet, starting at 0 units; managed scaling adds capacity up to the bound.
resource "aws_emr_instance_fleet" "task" {
  count = local.emr_on && var.emr_max_task_spot_units > 0 ? 1 : 0

  cluster_id                = aws_emr_cluster.this[0].id
  name                      = "task-spot"
  target_on_demand_capacity = 0
  target_spot_capacity      = 0

  dynamic "instance_type_configs" {
    for_each = toset(var.emr_task_instance_types)
    content {
      instance_type                              = instance_type_configs.value
      weighted_capacity                          = 1
      bid_price_as_percentage_of_on_demand_price = 100
    }
  }

  launch_specifications {
    spot_specification {
      allocation_strategy      = "price-capacity-optimized"
      timeout_action           = "SWITCH_TO_ON_DEMAND"
      timeout_duration_minutes = 10
    }
  }
}

resource "aws_emr_managed_scaling_policy" "this" {
  count = local.emr_on ? 1 : 0

  cluster_id = aws_emr_cluster.this[0].id

  compute_limits {
    unit_type                       = "InstanceFleetUnits"
    minimum_capacity_units          = 2
    maximum_capacity_units          = 2 + max(var.emr_max_task_spot_units, var.emr_ondemand_fallback_units)
    maximum_ondemand_capacity_units = 2 + var.emr_ondemand_fallback_units
    maximum_core_capacity_units     = 1
  }
}
