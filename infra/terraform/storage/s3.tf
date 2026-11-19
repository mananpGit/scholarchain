# Runtime-artifact bucket (storage.s3.bucket). Prefixes: raw, curated, graph, semantic-context,
# reports, logs; evidence-bundle overflow at curated/evidence-bundles/. Prefixes are key
# conventions, not resources.
#
# The Phase 6 bucket is NOT managed here. It appears only as a name in IAM resource ARNs
# (iam.tf), so no plan of this stack can create, change, import, or delete it.

locals {
  artifact_prefixes = ["raw", "curated", "graph", "semantic-context", "reports", "logs"]
}

resource "aws_s3_bucket" "artifacts" {
  bucket        = var.artifact_bucket_name
  force_destroy = false
}

resource "aws_s3_bucket_ownership_controls" "artifacts" {
  bucket = aws_s3_bucket.artifacts.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_public_access_block" "artifacts" {
  bucket                  = aws_s3_bucket.artifacts.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_versioning" "artifacts" {
  bucket = aws_s3_bucket.artifacts.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "artifacts" {
  bucket = aws_s3_bucket.artifacts.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = aws_kms_key.storage.arn
    }
    # Bucket Key cuts KMS request charges for SSE-KMS objects.
    bucket_key_enabled = true
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "artifacts" {
  bucket = aws_s3_bucket.artifacts.id

  # Lifecycle rules need versioning to be configured first.
  depends_on = [aws_s3_bucket_versioning.artifacts]

  rule {
    id     = "abort-incomplete-multipart"
    status = "Enabled"

    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }

  # Run outputs are immutable and keyed by run ID, so a noncurrent version only exists after a
  # human deletes or overwrites an object. Expire those versions to cap storage cost.
  rule {
    id     = "expire-noncurrent-versions"
    status = "Enabled"

    filter {}

    noncurrent_version_expiration {
      noncurrent_days = var.noncurrent_version_expiration_days
    }

    expiration {
      expired_object_delete_marker = true
    }
  }

  # Integration-suite objects. No role may delete S3 objects, so the bounded suite's writes
  # are removed only by expiry: current versions after 1 day, then the resulting noncurrent
  # versions 1 day later. Where this overlaps the logs/ and noncurrent rules, S3 honours the
  # shorter expiration (https://docs.aws.amazon.com/AmazonS3/latest/userguide/lifecycle-conflicts.html).
  rule {
    id     = "expire-storage-it-logs"
    status = "Enabled"

    filter {
      prefix = "logs/storage-it/"
    }

    expiration {
      days = 1
    }

    noncurrent_version_expiration {
      noncurrent_days = 1
    }
  }

  # SECURITY/DATA-RELEVANT: this rule removes current objects under logs/ after N days
  # (they become noncurrent versions first, then expire by the rule above).
  dynamic "rule" {
    for_each = var.logs_expiration_days > 0 ? [1] : []
    content {
      id     = "expire-logs"
      status = "Enabled"

      filter {
        prefix = "logs/"
      }

      expiration {
        days = var.logs_expiration_days
      }
    }
  }
}

# Deny any request that is not over TLS. SECURITY-RELEVANT (bucket policy).
data "aws_iam_policy_document" "artifacts_bucket" {
  statement {
    sid     = "DenyInsecureTransport"
    effect  = "Deny"
    actions = ["s3:*"]
    resources = [
      aws_s3_bucket.artifacts.arn,
      "${aws_s3_bucket.artifacts.arn}/*",
    ]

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
}

resource "aws_s3_bucket_policy" "artifacts" {
  bucket = aws_s3_bucket.artifacts.id
  policy = data.aws_iam_policy_document.artifacts_bucket.json

  depends_on = [aws_s3_bucket_public_access_block.artifacts]
}
