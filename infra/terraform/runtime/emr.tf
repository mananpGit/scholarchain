# Bounded EMR cluster (gated by enable_emr, default off). Default release emr-spark-8.1.0
# (Spark only; the Phase 6 Spark rounds ran on it). emr-7.x stays accepted for the Hadoop smoke
# path, with Hadoop and Spark installed.
# COSTS MONEY while it exists; creating it is an expensive scale change that the human approves
# before apply (docs/agents.md section 4). Terraform only creates the cluster. Submitting steps
# (aws emr add-steps, the Step Functions execution, emr-hadoop-smoke.sh --mode submit) is
# human-only, outside Claude Code.
#
# Bounds and failure handling:
#   - primary: 1 On-Demand node (emr_primary_instance_type); core: emr_core_instance_count
#     On-Demand nodes (emr_core_instance_type), one fleet unit each. Defaults are the Phase 6
#     shape: 1 x m5.xlarge primary, 2 x m5.2xlarge core.
#   - task (only when emr_max_task_units > 0): On-Demand, no Spot (a lost executor loses its
#     localCheckpoint blocks). It STARTS AT 1 UNIT: EMR refuses a fleet whose On-Demand and Spot
#     targets are both 0 (API InstanceFleetConfig; B attempt 1 AddInstanceFleet error). Managed
#     scaling (minimum = core units, maximum = core + emr_max_task_units, maximum core = core
#     units, all On-Demand) is expected to release the idle unit down to the minimum (Management
#     Guide managed-scaling-allocation-strategy.html, "Scenario 2: Scale task nodes only"). Each
#     task-node hour COSTS MONEY. EMR refuses a policy with maximum = minimum (Phase 15 A attempt
#     2), so at emr_max_task_units = 0 there is no fleet and no policy (fixed core size, path A).
#     The primary is outside the scaling limits (emr-managed-scaling.html).
#   - auto-termination after emr_idle_timeout_seconds idle. Idle detection does not fire while a
#     step hangs, so the bootstrap action also schedules a HARD power-off of every node
#     emr_max_lifetime_minutes after it bootstraps (files/emr-bootstrap.sh); the cluster fails to
#     start if that timer cannot be scheduled. No termination protection.
#   - logs to the EMR work bucket, expired by lifecycle.
#   - EMR auto-termination removes the cluster outside Terraform. The next plan with enable_emr
#     still true would CREATE A NEW CLUSTER; set enable_emr = false after a run. The NAT gateway
#     (enable_nat) keeps billing until it is turned off as well.

locals {
  emr_is_spark8 = startswith(var.emr_release_label, "emr-spark-")
  # emr-spark-8.x offers no "Hadoop" application (emr-spark810-release.html); YARN and HDFS
  # come with Spark.
  emr_applications = local.emr_is_spark8 ? ["Spark"] : ["Hadoop", "Spark"]
  # Fleet units: every core and task instance type has weighted_capacity 1.
  emr_core_units = var.emr_core_instance_count
  emr_max_units  = var.emr_core_instance_count + var.emr_max_task_units
}

# ------------------------------------------------------------------ EMR work bucket

# Gated separately (create_emr_bucket) so that turning EMR off keeps the logs and run outputs:
# the bucket is never emptied or removed by a gate change, only by the course cleanup.
locals {
  emr_bucket_on   = var.create_emr_bucket
  emr_bucket_name = "${local.name}-emr-${local.account_id}"
  emr_bucket_arn  = "arn:${local.partition}:s3:::${local.emr_bucket_name}"
}

resource "aws_s3_bucket" "emr" {
  #checkov:skip=CKV_AWS_144:Re-justified Phase 15 (bucket kept on from EMR run sequence step 1). Every object class is rebuildable: jars from git, inputs are uploaded copies of artifacts kept elsewhere, run outputs re-run from inputs and jar, logs are diagnostic. Versioning is on. A cross-region replica would need a second-region bucket, KMS key and replication role and double storage for no recovery need.
  #checkov:skip=CKV_AWS_18:Accepted, human decision Phase 15. Public, rebuildable data; versioning on with 7-day recovery of noncurrent versions (lifecycle below), and the node role has DeleteObject but not DeleteObjectVersion, so the 7-day recovery covers the node role; in this stack the only s3:DeleteObject grants are the EMR node role's (under pipeline/<env>/ and smoke/<env>/hadoop/); administrator identities outside the stack (the organisation-provided full-access role and the human's CLI admin user, detached at project end) also hold DeleteObjectVersion and sit outside that recovery (accepted risk, README); EMR step logs and run manifests record what each run wrote. Revisit before non-public data or a longer-lived bucket. Access logging to an SSE-S3 log bucket stays a follow-up, separately reviewed change (README).
  #checkov:skip=CKV2_AWS_62:Re-justified Phase 15 (bucket kept on). Nothing consumes object events: runs are tracked by EMR step status and run manifests, and uploads are made by the human. A notification without a consumer adds a target to secure and no information.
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

  # Defence in depth for review S3 and F1 (extended in Phase 15, review M3): the EMR node role can
  # never write, delete or abort uploads of what nodes execute or trust, whatever its IAM policy
  # says. Layout (README "EMR bucket layout"):
  #   bootstrap/                 the bootstrap script (Terraform)
  #   jars/<git-sha>/            step jars, uploaded by a human
  #   inputs/<input-id>/         run inputs (uploaded Phase 5 ER and Hadoop J09 outputs), by a human
  #   smoke/...                  emr-hadoop-smoke.sh uploads (artifacts/, manifests/, inputs/,
  #                              allowlisted-inputs/)
  #   pipeline/<env>/<experiment-id>/<run-id>/   run outputs, the only node-writable data prefix
  # pipeline/*/jars/* and pipeline/*/inputs/* are denied as well, so a jar or an input misplaced
  # under pipeline/ still cannot be replaced by a node. The S3 wildcard spans "/", so these two
  # also match any deeper key with a /jars/ or /inputs/ segment: no Spark output table or
  # partition may be named jars or inputs. Matched by aws:PrincipalArn so the bucket policy is
  # valid while the role does not exist (EMR off). SECURITY-RELEVANT.
  statement {
    sid     = "DenyNodeWritesToExecutables"
    effect  = "Deny"
    actions = ["s3:PutObject", "s3:DeleteObject", "s3:DeleteObjectVersion", "s3:AbortMultipartUpload"]
    resources = [
      "${aws_s3_bucket.emr[0].arn}/bootstrap/*",
      "${aws_s3_bucket.emr[0].arn}/jars/*",
      "${aws_s3_bucket.emr[0].arn}/inputs/*",
      "${aws_s3_bucket.emr[0].arn}/pipeline/*/jars/*",
      "${aws_s3_bucket.emr[0].arn}/pipeline/*/inputs/*",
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
  # source_hash, not etag (review F4): the bucket encrypts with SSE-KMS, so the object's ETag is not
  # an MD5 digest and an etag argument would show a change on every plan. source_hash is kept only
  # in state (provider docs, aws_s3_object), so the object is re-uploaded only when the file changes.
  source_hash = filemd5("${path.module}/files/emr-bootstrap.sh")
}

# ------------------------------------------------------------------ security configuration

resource "aws_emr_security_configuration" "this" {
  #checkov:skip=CKV_AWS_351:Accepted risk, Phase 12 review nit N7 (README "Accepted risks"; trivy AWS-0138). In-transit encryption covers node-to-node traffic only; public CC0 and Crossref-facts data; private subnets with no inbound path; about 2-hour clusters under the hard lifetime; S3 traffic is TLS by the DenyInsecureTransport bucket policies; enabling it needs a certificate bundle and provider and would change the Phase 6 recipe. Revisit before non-public data.
  count = local.emr_on ? 1 : 0

  name = "${local.name}-emr"
  configuration = jsonencode({
    EncryptionConfiguration = {
      # ACCEPTED RISK (Phase 12 review nit N7; README "Accepted risks"; trivy AWS-0138). This
      # setting covers node-to-node traffic only (shuffle, RPC, HDFS). The data is public
      # bibliographic data (CC0 and Crossref metadata facts, datasets/dataset-manifest.yaml); the
      # nodes sit in private subnets with no inbound path; a cluster lives about 2 hours under the
      # hard lifetime (emr_max_lifetime_minutes, 150 for runs A and B). S3 traffic is TLS anyway:
      # the EMR bucket and artifact bucket policies deny aws:SecureTransport = false
      # (DenyInsecureTransport, above and in ../storage/s3.tf). Turning it on needs a TLS
      # certificate bundle in S3 and a certificate provider, and would change the Phase 6 recipe
      # that A and B reproduce. Revisit before any non-public data runs on EMR.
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
  applications  = local.emr_applications
  service_role  = aws_iam_role.emr_service[0].arn
  log_uri       = "s3://${local.emr_bucket_name}/logs/"

  # AmazonEMRServicePolicy_v2 needs this user tag on the cluster itself: EMR propagates it to the
  # launch templates, instances, EBS volumes and ENIs it creates, and the policy's create
  # statements check it as aws:RequestTag (EMR Management Guide, emr-iam-role.html, and
  # emr-managed-iam-policies.html, "Tagging resources to use managed policies"). Without it
  # ec2:CreateLaunchTemplate was denied (Phase 15, A's first EMR-on). Merged with default_tags,
  # so Project and Environment stay on the cluster. SECURITY-RELEVANT: it lets the EMR service
  # role manage the EC2 resources EMR creates for this cluster, as the policy intends.
  tags = {
    for-use-with-amazon-emr-managed-policies = "true"
  }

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
      instance_type = var.emr_primary_instance_type
    }
  }

  core_instance_fleet {
    name                      = "core"
    target_on_demand_capacity = local.emr_core_units

    instance_type_configs {
      instance_type     = var.emr_core_instance_type
      weighted_capacity = 1

      ebs_config {
        size                 = var.emr_worker_ebs_size_gb
        type                 = "gp3"
        volumes_per_instance = 1
      }
    }

    launch_specifications {
      on_demand_specification {
        allocation_strategy = "lowest-price"
      }
    }
  }

  # Args: <environment> <git-sha-or-unset> <hard lifetime minutes>. The script exits non-zero,
  # failing cluster start, if it cannot schedule the hard power-off.
  bootstrap_action {
    name = "scholarchain-node-provenance-and-hard-lifetime"
    path = "s3://${local.emr_bucket_name}/bootstrap/emr-bootstrap.sh"
    args = [var.environment, var.image_tag == "" ? "unset" : var.image_tag, tostring(var.emr_max_lifetime_minutes)]
  }

  configurations_json = jsonencode(concat(
    var.emr_yarn_am_on_demand_label ? [
      {
        # EMR 7.x only: application masters only on On-Demand nodes (emr-master-core-task-nodes.html).
        Classification = "yarn-site"
        Properties = {
          "yarn.node-labels.enabled"                          = "true"
          "yarn.node-labels.am.default-node-label-expression" = "ON_DEMAND"
        }
      },
    ] : [],
    [
      {
        # S3A is the S3 connector on emr-spark-8.x (no EMRFS) and the default from EMR 7.10.
        # Request SSE-KMS with the storage CMK on every S3A write explicitly, so encryption does
        # not depend on the security configuration's EMRFS-era S3 setting being mapped to S3A.
        # The bucket default encryption (above) is the second layer.
        Classification = "core-site"
        Properties = {
          "fs.s3a.encryption.algorithm" = "SSE-KMS"
          "fs.s3a.encryption.key"       = var.storage_kms_key_arn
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
    ],
    local.emr_is_spark8 ? [] : [
      {
        Classification = "mapred-site"
        Properties = {
          "mapreduce.map.maxattempts"    = "4"
          "mapreduce.reduce.maxattempts" = "4"
        }
      },
    ],
  ))

  lifecycle {
    precondition {
      condition     = var.enable_nat
      error_message = "enable_emr needs enable_nat: EMR nodes in private subnets reach the EMR control plane through NAT."
    }

    precondition {
      condition     = var.create_emr_bucket
      error_message = "enable_emr needs create_emr_bucket = true (logs, bootstrap script, smoke runs)."
    }

    precondition {
      condition     = !(local.emr_is_spark8 && var.emr_yarn_am_on_demand_label)
      error_message = "emr_yarn_am_on_demand_label is documented for EMR 7.x only; it is refused on emr-spark-8.x, where an unassigned ON_DEMAND label would leave application masters pending."
    }
  }

  depends_on = [
    aws_iam_role_policy_attachment.emr_service,
    aws_iam_role_policy.emr_service_pass,
    aws_iam_role_policy.emr_service_ec2_read,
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
    aws_vpc_security_group_ingress_rule.emr_service_access_https_from_vpc,
    aws_kms_key.emr,
  ]
}

# On-Demand task fleet, starting at 1 unit. Not 0: EMR refuses a fleet whose targets are both 0
# (EMR API Reference, InstanceFleetConfig: "At least one of TargetSpotCapacity and
# TargetOnDemandCapacity should be greater than 0"; RunJobFlow uses the same structure). B attempt 1
# (run 20261125T221413Z-8fc3d7) failed here with target 0: AddInstanceFleet InvalidRequestException.
# Managed scaling (policy below, minimum = core units) is expected to release the idle unit down to
# the minimum and add it back up to emr_max_task_units (managed-scaling-allocation-strategy.html,
# "Scenario 2: Scale task nodes only"). Until it does, the unit bills: every task-node hour COSTS
# MONEY. No Spot (localCheckpoint blocks live on executors).
resource "aws_emr_instance_fleet" "task" {
  count = local.emr_on && var.emr_max_task_units > 0 ? 1 : 0

  cluster_id                = aws_emr_cluster.this[0].id
  name                      = "task-on-demand"
  target_on_demand_capacity = 1
  target_spot_capacity      = 0

  instance_type_configs {
    instance_type     = var.emr_task_instance_type
    weighted_capacity = 1

    ebs_config {
      size                 = var.emr_worker_ebs_size_gb
      type                 = "gp3"
      volumes_per_instance = 1
    }
  }

  launch_specifications {
    on_demand_specification {
      allocation_strategy = "lowest-price"
    }
  }

  lifecycle {
    # Managed scaling moves the target while the cluster runs; a later plan must not reset it.
    ignore_changes = [target_on_demand_capacity, target_spot_capacity]
  }
}

# Managed scaling limits apply to core and task nodes only; the primary node is outside them
# (emr-managed-scaling.html, "Managed scaling parameters"). Minimum = core units, so the task
# fleet's starting unit can be released. All On-Demand (MaximumOnDemandCapacityUnits = maximum).
# Only with task units: with emr_max_task_units = 0 the maximum would equal the minimum, which
# EMR refuses (PutManagedScalingPolicy ValidationException, Phase 15 A attempt 2).
resource "aws_emr_managed_scaling_policy" "this" {
  count = local.emr_on && var.emr_max_task_units > 0 ? 1 : 0

  cluster_id = aws_emr_cluster.this[0].id

  compute_limits {
    unit_type                       = "InstanceFleetUnits"
    minimum_capacity_units          = local.emr_core_units
    maximum_capacity_units          = local.emr_max_units
    maximum_ondemand_capacity_units = local.emr_max_units
    maximum_core_capacity_units     = local.emr_core_units
  }

  lifecycle {
    # Guards the count above against a later edit of the unit locals: refused at plan time
    # instead of by EMR after the cluster already exists.
    precondition {
      condition     = local.emr_max_units > local.emr_core_units
      error_message = "EMR managed scaling needs maximum_capacity_units greater than minimum_capacity_units (EMR refuses equal values: \"max capacity must be greater than min capacity\"). Set emr_max_task_units > 0, or have no scaling policy."
    }
  }

  # The task fleet exists before scaling may add task units to it.
  depends_on = [aws_emr_instance_fleet.task]
}
