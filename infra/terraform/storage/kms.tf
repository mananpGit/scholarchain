# One customer-managed key for the persistent stack: the artifact bucket (SSE-KMS with an S3
# Bucket Key), the six DynamoDB tables, and the S3 Vectors bucket. A CMK is used because S3
# Vectors SSE-KMS accepts only a customer-managed key ARN, and because the Neptune bulk-load
# role needs an explicit kms:Decrypt grant to read SSE-KMS objects.
# SECURITY-RELEVANT (KMS key policy).

data "aws_iam_policy_document" "storage_key" {
  # Standard account-root statement: lets IAM policies in this account govern key use. Without
  # it the key becomes unmanageable. Key administration itself is not delegated to any role here.
  statement {
    sid       = "EnableIamPoliciesInThisAccount"
    effect    = "Allow"
    actions   = ["kms:*"]
    resources = ["*"]

    principals {
      type        = "AWS"
      identifiers = ["arn:${local.partition}:iam::${local.account_id}:root"]
    }
  }

  # S3 Vectors background indexing must decrypt (s3-vectors-data-encryption.html).
  statement {
    sid       = "AllowS3VectorsIndexingDecrypt"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = ["*"]

    principals {
      type        = "Service"
      identifiers = ["indexing.s3vectors.amazonaws.com"]
    }

    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values = [
        "arn:${local.partition}:s3vectors:${var.region}:${local.account_id}:bucket/${var.vector_bucket_name}",
        "arn:${local.partition}:s3vectors:${var.region}:${local.account_id}:bucket/${var.vector_bucket_name}/*",
      ]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }

    condition {
      test     = "ForAnyValue:StringEquals"
      variable = "kms:EncryptionContextKeys"
      values   = ["aws:s3vectors:arn", "aws:s3vectors:resource-id"]
    }
  }
}

resource "aws_kms_key" "storage" {
  description             = "${local.name} storage: artifact bucket, DynamoDB tables, S3 Vectors"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = 30
  policy                  = data.aws_iam_policy_document.storage_key.json
}

resource "aws_kms_alias" "storage" {
  name          = "alias/${local.name}-storage"
  target_key_id = aws_kms_key.storage.key_id
}
