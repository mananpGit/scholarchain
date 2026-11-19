# S3 Vectors bucket and the five v1 indexes (STORAGE-DESIGN.md sections 6 and 14).
#
# Index mode: provider 6.73.0 exposes no index-mode argument on aws_s3vectors_vector_bucket or
# aws_s3vectors_index. Per s3-vectors-index-mode.html, only indexes in vector buckets created
# before 2026-09-30 default to CLASSIC; this bucket is created after that date, so its default
# index mode, and therefore each index's mode, is ENHANCED. Verify after apply with the
# read-only `aws s3vectors get-vector-bucket` and `aws s3vectors get-index` (see outputs.tf).
# If any index reports CLASSIC, do NOT fix it with an ad-hoc CLI call: ad-hoc mutation is not
# an implementation path. Escalate to the human, who chooses between a provider upgrade that
# exposes the index mode in Terraform and a human-approved, recorded exception.
#
# Non-filterable metadata keys cannot change after an index is created, so changing them in
# Terraform REPLACES the index (destroys its vectors). Treat any such plan as destructive.

locals {
  vector_index_names = [
    "researcher-profile-v1",
    "collaboration-community-v1",
    "paper-abstract-v1",
    "collaboration-path-v1",
    "topic-institution-summary-v1",
  ]

  vector_non_filterable_keys = [
    "textUri",
    "textSha256",
    "embeddingModelVersion",
    "runId",
    "entityId",
    "chunkOrdinal",
    "schemaVersion",
  ]
}

resource "aws_s3vectors_vector_bucket" "this" {
  vector_bucket_name = var.vector_bucket_name
  force_destroy      = false

  # Encryption cannot change after the vector bucket is created (s3-vectors-data-encryption.html).
  # Indexes inherit it.
  encryption_configuration = [{
    sse_type    = "aws:kms"
    kms_key_arn = aws_kms_key.storage.arn
  }]
}

resource "aws_s3vectors_index" "this" {
  for_each = toset(local.vector_index_names)

  vector_bucket_name = aws_s3vectors_vector_bucket.this.vector_bucket_name
  index_name         = each.key
  data_type          = "float32"
  dimension          = 1024
  distance_metric    = "cosine"

  metadata_configuration {
    non_filterable_metadata_keys = local.vector_non_filterable_keys
  }

  lifecycle {
    # An index replacement deletes every vector in it. Refuse it at plan time; a deliberate
    # retirement goes through a new -v2 index and a reviewed removal of this guard.
    prevent_destroy = true
  }
}
