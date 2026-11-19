# IAM for the Neptune burst. EVERY STATEMENT IN THIS FILE IS SECURITY-RELEVANT and needs human
# approval before apply.
#
# 1. The bulk-load role, trusted by rds.amazonaws.com and associated with the cluster
#    (bulk-load-tutorial-IAM.html), may read only the load-source prefix of the artifact bucket
#    and decrypt it through S3.
# 2. Inline policies on the three persistent roles (looked up by name, so the storage stack must
#    be applied first), scoped to this burst's cluster resource ID. They are destroyed with the
#    burst. Neptune data actions per iam-dp-actions.html. The legacy catch-all
#    `neptune-db:connect` is deliberately NOT granted, and no principal gets WriteDataViaQuery,
#    DeleteDataViaQuery, or ResetDatabase.

locals {
  neptune_data_arn = "arn:${local.partition}:neptune-db:${var.region}:${local.account_id}:${aws_neptune_cluster.this.cluster_resource_id}/*"
  artifacts_arn    = "arn:${local.partition}:s3:::${var.artifact_bucket_name}"
}

data "aws_iam_role" "runtime" {
  name = var.runtime_role_name
}

data "aws_iam_role" "loader" {
  name = var.loader_role_name
}

data "aws_iam_role" "integration" {
  name = var.integration_role_name
}

# ------------------------------------------------------------------ bulk-load role

data "aws_iam_policy_document" "bulk_load_trust" {
  statement {
    sid     = "NeptuneAssumesForBulkLoad"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["rds.amazonaws.com"]
    }
  }
}

data "aws_iam_policy_document" "bulk_load" {
  statement {
    sid       = "ReadLoadSourceObjects"
    actions   = ["s3:GetObject"]
    resources = ["${local.artifacts_arn}/${var.load_source_prefix}*"]
  }

  statement {
    sid       = "ListLoadSourcePrefix"
    actions   = ["s3:ListBucket"]
    resources = [local.artifacts_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${var.load_source_prefix}*"]
    }
  }

  statement {
    sid       = "GetArtifactBucketLocation"
    actions   = ["s3:GetBucketLocation"]
    resources = [local.artifacts_arn]
  }

  # The artifact bucket is SSE-KMS; without this the load fails with LOAD_FAILED.
  statement {
    sid       = "DecryptLoadSourceViaS3"
    actions   = ["kms:Decrypt"]
    resources = [var.artifact_kms_key_arn]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = ["s3.${var.region}.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "bulk_load" {
  name                 = "${local.name}-neptune-bulk-load"
  description          = "Assumed by Neptune to read bulk-load files from the artifact bucket load-source prefix."
  assume_role_policy   = data.aws_iam_policy_document.bulk_load_trust.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "bulk_load" {
  name   = "neptune-bulk-load-s3-read"
  role   = aws_iam_role.bulk_load.id
  policy = data.aws_iam_policy_document.bulk_load.json
}

# ------------------------------------------------------------------ data-plane grants

# Runtime and integration suite: read-only openCypher.
data "aws_iam_policy_document" "neptune_read" {
  statement {
    sid       = "ReadViaOpenCypherOnly"
    actions   = ["neptune-db:ReadDataViaQuery"]
    resources = [local.neptune_data_arn]
    condition {
      test     = "StringEquals"
      variable = "neptune-db:QueryLanguage"
      values   = ["OpenCypher"]
    }
  }

  statement {
    sid       = "QueryStatus"
    actions   = ["neptune-db:GetQueryStatus"]
    resources = [local.neptune_data_arn]
  }
}

# Load operator (the loader role): bulk-loader job actions only.
data "aws_iam_policy_document" "neptune_load_operator" {
  statement {
    sid = "BulkLoaderJobs"
    actions = [
      "neptune-db:StartLoaderJob",
      "neptune-db:GetLoaderJobStatus",
      "neptune-db:ListLoaderJobs",
    ]
    resources = [local.neptune_data_arn]
  }
}

resource "aws_iam_role_policy" "runtime_neptune_read" {
  name   = "neptune-burst-read"
  role   = data.aws_iam_role.runtime.name
  policy = data.aws_iam_policy_document.neptune_read.json
}

resource "aws_iam_role_policy" "integration_neptune_read" {
  name   = "neptune-burst-read"
  role   = data.aws_iam_role.integration.name
  policy = data.aws_iam_policy_document.neptune_read.json
}

resource "aws_iam_role_policy" "loader_neptune_load" {
  name   = "neptune-burst-load-operator"
  role   = data.aws_iam_role.loader.name
  policy = data.aws_iam_policy_document.neptune_load_operator.json
}
