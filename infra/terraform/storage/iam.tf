# IAM for the storage layer (STORAGE-DESIGN.md section 14). EVERY STATEMENT IN THIS FILE IS
# SECURITY-RELEVANT and needs human approval before apply.
#
# Three separate roles: runtime, loader, integration-test. Neptune data-plane permissions are
# NOT here: the cluster resource ID changes on every burst, so the neptune-burst stack attaches
# them to these roles (by name) scoped to the live cluster, and removes them on destroy.
# No role gets DeleteTable, CreateTable, s3:DeleteObject, or any wildcard action.
#
# KMS (shared statement): kms:Decrypt and kms:GenerateDataKey via S3, DynamoDB and S3 Vectors.
# kms:DescribeKey is not granted to these roles:
# - DynamoDB needs DescribeKey and CreateGrant only from the principal that creates the table
#   (the human applying), and uses its own grants afterwards
#   (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/encryption.usagenotes.html).
# - S3 Vectors lists only kms:Decrypt (vector operations) and kms:GenerateDataKey (bucket
#   creation) for IAM principals, with kms:ViaService "s3vectors.<region>.amazonaws.com"
#   (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-data-encryption.html).

locals {
  table_arns       = { for k, t in aws_dynamodb_table.this : k => t.arn }
  all_table_arns   = values(local.table_arns)
  all_index_arns   = [for arn in local.all_table_arns : "${arn}/index/*"]
  vector_idx_arns  = [for i in aws_s3vectors_index.this : i.index_arn]
  artifacts_arn    = aws_s3_bucket.artifacts.arn
  phase6_arn       = "arn:${local.partition}:s3:::${var.phase6_bucket_name}"
  kms_via_services = ["s3.${var.region}.amazonaws.com", "dynamodb.${var.region}.amazonaws.com", "s3vectors.${var.region}.amazonaws.com"]

  phase6_read_prefixes = compact([var.phase6_export_prefix, var.phase6_load_source_prefix])
  # The integration suite writes S3 objects only here; lifecycle expires them (s3.tf).
  it_prefixes = ["logs/storage-it/"]
}

# ---------------------------------------------------------------- trust policies

data "aws_iam_policy_document" "trust_runtime" {
  statement {
    sid     = "AssumeByNamedPrincipals"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = var.runtime_trusted_principal_arns
    }
  }
}

data "aws_iam_policy_document" "trust_loader" {
  statement {
    sid     = "AssumeByNamedPrincipals"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = var.loader_trusted_principal_arns
    }
  }
}

data "aws_iam_policy_document" "trust_integration" {
  statement {
    sid     = "AssumeByNamedPrincipals"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = var.integration_trusted_principal_arns
    }
  }
}

# ---------------------------------------------------------------- shared KMS statement

# Use of the stack CMK only through S3, DynamoDB and S3 Vectors in this region.
data "aws_iam_policy_document" "kms_via_storage_services" {
  statement {
    sid       = "UseStorageKeyViaStorageServices"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [aws_kms_key.storage.arn]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = local.kms_via_services
    }
  }
}

# ---------------------------------------------------------------- runtime role

data "aws_iam_policy_document" "runtime" {
  source_policy_documents = [data.aws_iam_policy_document.kms_via_storage_services.json]

  statement {
    sid       = "DynamoDbGetAllTables"
    actions   = ["dynamodb:GetItem"]
    resources = local.all_table_arns
  }

  statement {
    sid       = "DynamoDbQueryAllTablesAndIndexes"
    actions   = ["dynamodb:Query"]
    resources = concat(local.all_table_arns, local.all_index_arns)
  }

  statement {
    sid     = "DynamoDbPutRuntimeRecords"
    actions = ["dynamodb:PutItem"]
    resources = [
      local.table_arns["query-session"],
      local.table_arns["evidence-bundle"],
    ]
  }

  statement {
    sid       = "S3VectorsRead"
    actions   = ["s3vectors:QueryVectors", "s3vectors:GetVectors", "s3vectors:GetIndex"]
    resources = local.vector_idx_arns
  }

  statement {
    sid     = "S3ReadContextAndCurated"
    actions = ["s3:GetObject"]
    resources = [
      "${local.artifacts_arn}/semantic-context/*",
      "${local.artifacts_arn}/curated/*",
    ]
  }

  statement {
    sid       = "S3WriteEvidenceBundleOverflow"
    actions   = ["s3:PutObject"]
    resources = ["${local.artifacts_arn}/curated/evidence-bundles/*"]
  }
}

resource "aws_iam_role" "runtime" {
  name                 = "${local.name}-storage-runtime"
  description          = "ScholarChain runtime: read stores, write query sessions, evidence bundles and bundle overflow."
  assume_role_policy   = data.aws_iam_policy_document.trust_runtime.json
  max_session_duration = var.max_session_duration_seconds
}

resource "aws_iam_role_policy" "runtime" {
  name   = "storage-runtime"
  role   = aws_iam_role.runtime.id
  policy = data.aws_iam_policy_document.runtime.json
}

# ---------------------------------------------------------------- loader role

data "aws_iam_policy_document" "loader" {
  source_policy_documents = [data.aws_iam_policy_document.kms_via_storage_services.json]

  statement {
    sid       = "DynamoDbLoadAllTables"
    actions   = ["dynamodb:PutItem", "dynamodb:GetItem", "dynamodb:Query", "dynamodb:BatchWriteItem"]
    resources = local.all_table_arns
  }

  statement {
    sid       = "DynamoDbQueryAllIndexes"
    actions   = ["dynamodb:Query"]
    resources = local.all_index_arns
  }

  # Phase 12: ListVectors added (read-only, index-scoped) so the loader can audit a whole index
  # for stale model versions and duplicate keys; Phase 8 found it missing. In-place update of
  # aws_iam_role_policy.loader only.
  statement {
    sid       = "S3VectorsLoad"
    actions   = ["s3vectors:QueryVectors", "s3vectors:GetVectors", "s3vectors:GetIndex", "s3vectors:PutVectors", "s3vectors:ListVectors"]
    resources = local.vector_idx_arns
  }

  statement {
    sid       = "S3ArtifactObjectsUnderKnownPrefixes"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = [for p in local.artifact_prefixes : "${local.artifacts_arn}/${p}/*"]
  }

  statement {
    sid       = "S3ListArtifactPrefixes"
    actions   = ["s3:ListBucket"]
    resources = [local.artifacts_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = [for p in local.artifact_prefixes : "${p}/*"]
    }
  }

  dynamic "statement" {
    for_each = var.grant_loader_phase6_export_read ? [1] : []
    content {
      sid       = "Phase6ReadExportAndLoadSourceObjects"
      actions   = ["s3:GetObject"]
      resources = [for p in local.phase6_read_prefixes : "${local.phase6_arn}/${p}*"]
    }
  }

  dynamic "statement" {
    for_each = var.grant_loader_phase6_export_read ? [1] : []
    content {
      sid       = "Phase6ListExportAndLoadSourcePrefixes"
      actions   = ["s3:ListBucket"]
      resources = [local.phase6_arn]
      condition {
        test     = "StringLike"
        variable = "s3:prefix"
        values   = [for p in local.phase6_read_prefixes : "${p}*"]
      }
    }
  }
}

resource "aws_iam_role" "loader" {
  name                 = "${local.name}-storage-loader"
  description          = "ScholarChain loader: write DynamoDB, S3 Vectors and artifact objects. No delete."
  assume_role_policy   = data.aws_iam_policy_document.trust_loader.json
  max_session_duration = var.max_session_duration_seconds
}

resource "aws_iam_role_policy" "loader" {
  name   = "storage-loader"
  role   = aws_iam_role.loader.id
  policy = data.aws_iam_policy_document.loader.json
}

# ---------------------------------------------------------------- integration-test role

# SECURITY-RELEVANT: the only role with any delete permission. DeleteItem is limited to the two
# tables the suite writes (RunLedger, ArtifactRegistry); DeleteVectors to the five indexes. IAM
# cannot restrict either to the suite's it-<8 hex> keys; the suite's exact-item cleanup and
# its cleanup: log lines are the control for that.
# S3 policy: NO S3 deletes by any role. The suite writes only under logs/storage-it/, and its
# objects (current and noncurrent versions) expire through the 1-day lifecycle rule
# expire-storage-it-logs in s3.tf. No s3:DeleteObject or s3:DeleteObjectVersion is granted.
data "aws_iam_policy_document" "integration" {
  source_policy_documents = [data.aws_iam_policy_document.kms_via_storage_services.json]

  statement {
    # STORAGE-DESIGN.md section 14: the suite writes only RunLedger and ArtifactRegistry, so no
    # access to the other four tables and no BatchWriteItem.
    sid     = "DynamoDbReadWriteSuiteTables"
    actions = ["dynamodb:PutItem", "dynamodb:GetItem", "dynamodb:Query"]
    resources = [
      local.table_arns["run-ledger"],
      local.table_arns["artifact-registry"],
    ]
  }

  statement {
    sid     = "DynamoDbQuerySuiteTableIndexes"
    actions = ["dynamodb:Query"]
    resources = [
      "${local.table_arns["run-ledger"]}/index/*",
      "${local.table_arns["artifact-registry"]}/index/*",
    ]
  }

  statement {
    sid     = "DynamoDbExactItemCleanup"
    actions = ["dynamodb:DeleteItem"]
    resources = [
      local.table_arns["run-ledger"],
      local.table_arns["artifact-registry"],
    ]
  }

  statement {
    sid = "S3VectorsReadWriteAndExactKeyCleanup"
    actions = [
      "s3vectors:QueryVectors",
      "s3vectors:GetVectors",
      "s3vectors:GetIndex",
      "s3vectors:PutVectors",
      "s3vectors:DeleteVectors",
    ]
    resources = local.vector_idx_arns
  }

  statement {
    sid       = "S3StorageItObjects"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = [for p in local.it_prefixes : "${local.artifacts_arn}/${p}*"]
  }

  statement {
    sid       = "S3ListStorageItPrefixes"
    actions   = ["s3:ListBucket"]
    resources = [local.artifacts_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = [for p in local.it_prefixes : "${p}*"]
    }
  }
}

resource "aws_iam_role" "integration" {
  name                 = "${local.name}-storage-integration-test"
  description          = "ScholarChain bounded storage integration suite: exact-item cleanup deletes only."
  assume_role_policy   = data.aws_iam_policy_document.trust_integration.json
  max_session_duration = var.max_session_duration_seconds
}

resource "aws_iam_role_policy" "integration" {
  name   = "storage-integration-test"
  role   = aws_iam_role.integration.id
  policy = data.aws_iam_policy_document.integration.json
}
